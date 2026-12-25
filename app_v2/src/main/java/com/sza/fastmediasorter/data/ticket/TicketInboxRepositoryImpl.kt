package com.sza.fastmediasorter.data.ticket

import android.content.Context
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.transfer.isHostUnreachable
import com.sza.fastmediasorter.domain.model.ticket.TicketDestination
import com.sza.fastmediasorter.domain.model.ticket.TicketOutboxEntry
import com.sza.fastmediasorter.domain.model.ticket.TicketOutboxState
import com.sza.fastmediasorter.domain.model.ticket.TicketProject
import com.sza.fastmediasorter.domain.ticket.RestoredTicketDraft
import com.sza.fastmediasorter.domain.ticket.TicketDeliveryReport
import com.sza.fastmediasorter.domain.ticket.TicketDraft
import com.sza.fastmediasorter.domain.ticket.TicketInboxRepository
import com.sza.fastmediasorter.domain.ticket.TicketUploadProgress
import com.sza.fastmediasorter.worker.TicketInboxDeliveryWorker
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * S4554 / S5601: the outbox on disk, delivered into the configured inbox.
 *
 * Three mutexes keep local store mutations responsive while network work runs:
 * - [deliveryMutex] serializes [deliverQueued] passes so one packet is uploaded once.
 * - [syncMutex] serializes [syncStatuses] passes across sent packets.
 * - [storeMutex] is a leaf lock guarding disk [store] access and [publish] with zero network I/O;
 *   [deliveryMutex] and [syncMutex] never acquire each other and only take [storeMutex] around snapshots/writes.
 */
@Singleton
class TicketInboxRepositoryImpl @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val store: TicketOutboxStore,
    private val inbox: GoogleDriveTicketInboxDataSource,
    private val folderInbox: ResourceTicketInboxDataSource,
    private val exchangeInbox: ExchangeTicketInboxDataSource,
    @IoDispatcher private val io: CoroutineDispatcher
) : TicketInboxRepository {

    private val storeMutex = Mutex()
    private val deliveryMutex = Mutex()
    private val syncMutex = Mutex()
    private val entries = MutableStateFlow<List<TicketOutboxEntry>>(emptyList())
    private val activeUpload = MutableStateFlow<TicketUploadProgress?>(null)

    @Volatile private var driveSignedOutNoted: Boolean = false

    override val outbox: StateFlow<List<TicketOutboxEntry>> = entries.asStateFlow()
    override val uploadProgress: StateFlow<TicketUploadProgress?> = activeUpload.asStateFlow()

    override suspend fun stage(draft: TicketDraft): Result<String> = withContext(io) {
        val needsBinding = draft.destination == TicketDestination.ExchangeDirect &&
            draft.exchangeAccountIdentity == null
        val boundDraft = if (needsBinding) {
            draft.copy(exchangeAccountIdentity = exchangeInbox.currentAccountIdentity())
        } else {
            draft
        }
        storeMutex.withLock {
            runCatching { store.stage(boundDraft).manifest.packetId }
                .onFailure { it.rethrowIfCancellation() }
                .onSuccess { TicketInboxDeliveryWorker.enqueue(context) }
                .also { publish() }
        }
    }

    override suspend fun findDuplicate(draft: TicketDraft): TicketOutboxEntry? = withStoreLock {
        store.findMatchingActive(draft)
    }

    override suspend fun resend(packetId: String): Result<String> = withContext(io) {
        val fallbackAccount = exchangeInbox.currentAccountIdentity()
        storeMutex.withLock {
            runCatching { store.restage(packetId, fallbackAccount).manifest.packetId }
                .onFailure { it.rethrowIfCancellation() }
                .onSuccess { TicketInboxDeliveryWorker.enqueue(context) }
                .also { publish() }
        }
    }

    override suspend fun restore(packetId: String): Result<RestoredTicketDraft> = withStoreLock {
        runCatching {
            store.readDraft(packetId) ?: throw IOException("ticket content is no longer on this device")
        }.onFailure { it.rethrowIfCancellation() }
    }

    override fun scheduleDelivery() = TicketInboxDeliveryWorker.enqueue(context)

    // The Drive auth restore surfaces auth, IO and state failures alike; any of them only means
    // "not signed in now", so packets stay queued for the next worker run.
    @Suppress("TooGenericExceptionCaught")
    override suspend fun deliverQueued(): TicketDeliveryReport = withContext(io) {
        deliveryMutex.withLock {
            val pending = storeMutex.withLock {
                store.list().filter {
                    it.entry.state == TicketOutboxState.QUEUED || it.entry.state == TicketOutboxState.WAITING
                }
            }
            var delivered = 0
            var blocked = 0
            if (pending.isNotEmpty()) {
                // S4573: a resource-folder packet needs no Drive sign-in, so only check when one goes to Drive.
                val driveAsked = inbox.isReachable && pending.any { it.entry.destination == TicketDestination.Drive }
                val signedIn = driveAsked && try {
                    inbox.ensureSignedIn().also { if (it) driveSignedOutNoted = false }
                } catch (e: Exception) {
                    e.rethrowIfCancellation()
                    Timber.w(e, "Ticket inbox sign-in check failed, packets stay queued")
                    false
                }
                val unreachableFolders = mutableMapOf<Long, String>()
                var driveUnreachable: String? = null
                pending.forEach { packet ->
                    val outcome = deliverPacket(packet, signedIn, unreachableFolders, driveUnreachable)
                    driveUnreachable = outcome.driveUnreachable
                    if (outcome.delivered) delivered++
                    if (outcome.blocked) blocked++
                }
            } else {
                storeMutex.withLock { publish() }
            }
            val awaitingVerdict = entries.value.count { it.isAwaitingVerdict }
            TicketDeliveryReport(
                delivered = delivered,
                waiting = pending.size - delivered,
                blocked = blocked,
                awaitingVerdict = awaitingVerdict,
            )
        }
    }

    private suspend fun deliverPacket(
        packet: StagedTicketPacket,
        driveSignedIn: Boolean,
        unreachableFolders: MutableMap<Long, String>,
        driveUnreachable: String?,
    ): PacketDeliveryOutcome {
        val effectiveAccount = if (packet.entry.destination == TicketDestination.ExchangeDirect) {
            packet.entry.exchangeAccountIdentity ?: exchangeInbox.currentAccountIdentity()
        } else {
            null
        }
        var updatedDriveUnreachable = driveUnreachable
        activeUpload.value = TicketUploadProgress(packet.entry.packetId, 0L, packet.manifest.totalSizeBytes)
        val failure = try {
            if (packet.entry.destination == TicketDestination.Drive && driveUnreachable != null) {
                driveUnreachable
            } else {
                uploadFailure(
                    packet = packet,
                    driveSignedIn = driveSignedIn,
                    unreachableFolders = unreachableFolders,
                    accountIdentity = effectiveAccount,
                    onDriveUnreachable = { reason ->
                        if (updatedDriveUnreachable == null) updatedDriveUnreachable = reason
                    },
                )
            }
        } finally {
            activeUpload.value = null
        }
        val next = if (failure == null) {
            Timber.i("Ticket packet delivered: ${packet.entry.packetId}")
            packet.entry.copy(
                state = TicketOutboxState.SENT,
                failure = null,
                exchangeAccountIdentity = effectiveAccount,
            )
        } else {
            packet.entry.copy(
                state = TicketOutboxState.WAITING,
                failure = failure,
                exchangeAccountIdentity = effectiveAccount,
            )
        }
        storeMutex.withLock {
            if (packet.folder.isDirectory) {
                store.update(packet, next)
            }
            publish()
        }
        return PacketDeliveryOutcome(
            delivered = failure == null,
            blocked = failure != null && failure in TicketOutboxEntry.USER_BLOCKED_FAILURES,
            driveUnreachable = updatedDriveUnreachable,
        )
    }

    override suspend fun syncStatuses(): Result<Unit> = withContext(io) {
        syncMutex.withLock {
            val sent = storeMutex.withLock {
                store.list().filter {
                    it.entry.state == TicketOutboxState.SENT || it.entry.state == TicketOutboxState.RECEIVED
                }
            }
            val unreachableFolders = mutableSetOf<Long>()
            var deferredFailure: Throwable? = null
            var logFailure = true
            val outcome = runCatching<Unit> {
                val viaDrive = readableDrivePackets(sent)
                sent.forEach { packet ->
                    when (val destination = packet.entry.destination) {
                        is TicketDestination.Folder -> {
                            if (destination.resourceId !in unreachableFolders) {
                                try {
                                    val verdict = folderInbox.readVerdict(destination.resourceId, packet.entry.packetId)
                                    applyVerdict(packet, verdict)
                                } catch (e: IOException) {
                                    unreachableFolders.add(destination.resourceId)
                                    if (deferredFailure == null) deferredFailure = e
                                    Timber.w(
                                        "Ticket inbox folder %d unreachable, skipping remaining packets: %s",
                                        destination.resourceId,
                                        e.message
                                    )
                                }
                            }
                        }
                        TicketDestination.ExchangeDirect ->
                            applyVerdict(
                                packet,
                                exchangeInbox.readVerdict(packet.entry.packetId, packet.entry.exchangeAccountIdentity),
                            )
                        TicketDestination.Drive -> Unit
                    }
                }
                if (viaDrive.isNotEmpty()) {
                    if (!inbox.ensureSignedIn()) {
                        if (!driveSignedOutNoted) {
                            driveSignedOutNoted = true
                            Timber.w("Ticket inbox status read skipped: Google Drive is not signed in")
                        } else {
                            Timber.d("Ticket inbox status read skipped: Google Drive is still not signed in")
                        }
                        logFailure = false
                        throw IOException(TicketOutboxEntry.NOT_SIGNED_IN_FAILURE)
                    }
                    driveSignedOutNoted = false
                    viaDrive.forEach { packet -> applyVerdict(packet, inbox.readVerdict(packet.entry.packetId)) }
                }
                deferredFailure?.let {
                    logFailure = false
                    throw it
                }
            }.onFailure {
                it.rethrowIfCancellation()
                if (logFailure) Timber.w(it, "Ticket inbox status read failed")
            }
            storeMutex.withLock { publish() }
            outcome
        }
    }

    override suspend fun loadProjects(destination: TicketDestination): List<TicketProject>? = withContext(io) {
        runCatching {
            when (destination) {
                TicketDestination.Drive -> if (inbox.isReachable && inbox.ensureSignedIn()) {
                    driveSignedOutNoted = false
                    inbox.readProjects()
                } else {
                    null
                }
                TicketDestination.ExchangeDirect -> exchangeInbox.readProjects()
                is TicketDestination.Folder -> null
            }
        }
            .onFailure {
                it.rethrowIfCancellation()
                Timber.w(it, "Ticket inbox projects unreadable")
            }
            .getOrNull()
    }

    override suspend fun discard(packetId: String) = withStoreLock {
        store.delete(packetId)
        publish()
    }

    override suspend fun discardAll(packetIds: List<String>) = withStoreLock {
        packetIds.forEach { store.delete(it) }
        publish()
    }

    override suspend fun refreshOutbox() = withStoreLock { publish() }

    /**
     * FMSAND-5828: the sent Drive packets whose answer this edition can read. Where the inbox is out of reach,
     * what an earlier edition sent is marked once, so nothing keeps polling for an answer that cannot arrive.
     */
    private suspend fun readableDrivePackets(sent: List<StagedTicketPacket>): List<StagedTicketPacket> {
        val viaDrive = sent.filter { it.entry.destination == TicketDestination.Drive }
        if (viaDrive.isEmpty() || inbox.isReachable) return viaDrive
        storeMutex.withLock {
            viaDrive.filter { it.entry.isAwaitingVerdict && it.folder.isDirectory }.forEach { packet ->
                val marked = packet.entry.copy(failure = TicketOutboxEntry.DRIVE_ROUTE_UNAVAILABLE_FAILURE)
                store.update(packet, marked)
            }
        }
        return emptyList()
    }

    private suspend fun applyVerdict(packet: StagedTicketPacket, verdict: TicketInboxVerdict) {
        val next = when (verdict) {
            TicketInboxVerdict.Received ->
                if (packet.entry.state != TicketOutboxState.RECEIVED) {
                    packet.entry.copy(state = TicketOutboxState.RECEIVED)
                } else {
                    null
                }
            is TicketInboxVerdict.Done ->
                packet.entry.copy(state = TicketOutboxState.PROCESSED, tickets = verdict.result.tickets)
            is TicketInboxVerdict.Failed ->
                packet.entry.copy(state = TicketOutboxState.FAILED, failure = refusalLine(verdict))
            TicketInboxVerdict.Pending -> null
        } ?: return
        storeMutex.withLock {
            if (packet.folder.isDirectory) {
                store.update(packet, next)
                publish()
            }
        }
    }

    private suspend fun uploadFailure(
        packet: StagedTicketPacket,
        driveSignedIn: Boolean,
        unreachableFolders: MutableMap<Long, String>,
        accountIdentity: String?,
        onDriveUnreachable: (String) -> Unit,
    ): String? {
        return when (val destination = packet.entry.destination) {
            TicketDestination.Drive -> when {
                !inbox.isReachable -> TicketOutboxEntry.DRIVE_ROUTE_UNAVAILABLE_FAILURE
                driveSignedIn ->
                    attemptUpload(onUnreachable = onDriveUnreachable) { inbox.upload(packet.folder, packet.manifest) }
                else -> TicketOutboxEntry.NOT_SIGNED_IN_FAILURE
            }
            is TicketDestination.Folder ->
                unreachableFolders[destination.resourceId] ?: attemptUpload(
                    onUnreachable = { reason -> unreachableFolders.putIfAbsent(destination.resourceId, reason) }
                ) { folderInbox.upload(destination.resourceId, packet.folder, packet.manifest) }
            TicketDestination.ExchangeDirect ->
                attemptUpload {
                    exchangeInbox.upload(packet.folder, packet.manifest, accountIdentity) { sent, total ->
                        activeUpload.value = TicketUploadProgress(packet.entry.packetId, sent, total)
                    }
                }
        }
    }

    private suspend fun attemptUpload(
        onUnreachable: ((String) -> Unit)? = null,
        upload: suspend () -> Unit
    ): String? = try {
        upload()
        null
    } catch (error: IOException) {
        Timber.w(error, "Ticket packet upload failed")
        val reason = error.message ?: error.javaClass.simpleName
        if (onUnreachable != null && isHostUnreachable(error)) onUnreachable(reason)
        reason
    }

    private fun refusalLine(verdict: TicketInboxVerdict.Failed): String =
        listOfNotNull(verdict.refusal.error, verdict.refusal.detail).joinToString(": ")

    private fun publish() {
        entries.value = store.list().map { it.entry }
    }

    override suspend fun lastDestination(): TicketDestination? = withStoreLock {
        store.readLastDestination()
    }

    override suspend fun saveLastDestination(destination: TicketDestination) = withStoreLock {
        runCatching { store.writeLastDestination(destination) }
            .onFailure { error ->
                error.rethrowIfCancellation()
                Timber.w(error, "Could not save ticket composer destination")
            }
        Unit
    }

    private suspend fun <T> withStoreLock(block: suspend () -> T): T =
        withContext(io) { storeMutex.withLock { block() } }

    private data class PacketDeliveryOutcome(
        val delivered: Boolean,
        val blocked: Boolean,
        val driveUnreachable: String? = null,
    )
}
