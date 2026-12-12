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
 * S4554: the outbox on disk, delivered into the Drive inbox.
 *
 * One mutex serializes staging, delivery and the read-back: the worker and the composer's refresh can
 * run at the same moment, and two uploads of one packet would race on the same Drive folder.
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

    private val mutex = Mutex()
    private val entries = MutableStateFlow<List<TicketOutboxEntry>>(emptyList())
    private val activeUpload = MutableStateFlow<TicketUploadProgress?>(null)

    @Volatile private var driveSignedOutNoted: Boolean = false

    override val outbox: StateFlow<List<TicketOutboxEntry>> = entries.asStateFlow()
    override val uploadProgress: StateFlow<TicketUploadProgress?> = activeUpload.asStateFlow()

    override suspend fun stage(draft: TicketDraft): Result<String> = locked {
        val needsBinding = draft.destination == TicketDestination.ExchangeDirect &&
            draft.exchangeAccountIdentity == null
        val boundDraft = if (needsBinding) {
            draft.copy(exchangeAccountIdentity = exchangeInbox.currentAccountIdentity())
        } else {
            draft
        }
        runCatching { store.stage(boundDraft).manifest.packetId }
            .onFailure { it.rethrowIfCancellation() }
            .onSuccess { TicketInboxDeliveryWorker.enqueue(context) }
            .also { publish() }
    }

    override suspend fun findDuplicate(draft: TicketDraft): TicketOutboxEntry? = locked {
        store.findMatchingActive(draft)
    }

    override suspend fun resend(packetId: String): Result<String> = locked {
        val fallbackAccount = exchangeInbox.currentAccountIdentity()
        runCatching { store.restage(packetId, fallbackAccount).manifest.packetId }
            .onFailure { it.rethrowIfCancellation() }
            .onSuccess { TicketInboxDeliveryWorker.enqueue(context) }
            .also { publish() }
    }

    override suspend fun restore(packetId: String): Result<RestoredTicketDraft> = locked {
        runCatching {
            store.readDraft(packetId) ?: throw IOException("ticket content is no longer on this device")
        }.onFailure { it.rethrowIfCancellation() }
    }

    override fun scheduleDelivery() = TicketInboxDeliveryWorker.enqueue(context)

    // The Drive auth restore surfaces auth, IO and state failures alike; any of them only means
    // "not signed in now", so packets stay queued for the next worker run.
    @Suppress("TooGenericExceptionCaught")
    override suspend fun deliverQueued(): TicketDeliveryReport = locked {
        val pending = store.list().filter {
            it.entry.state == TicketOutboxState.QUEUED || it.entry.state == TicketOutboxState.WAITING
        }
        var delivered = 0
        var blocked = 0
        if (pending.isNotEmpty()) {
            // S4573: a packet bound for a resource folder needs no Drive sign-in, so only ask when one goes to Drive.
            val signedIn = pending.any { it.entry.destination == TicketDestination.Drive } && try {
                inbox.ensureSignedIn().also { if (it) driveSignedOutNoted = false }
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.w(e, "Ticket inbox sign-in check failed, packets stay queued")
                false
            }
            val unreachableFolders = mutableMapOf<Long, String>()
            pending.forEach { packet ->
                val effectiveAccount = if (packet.entry.destination == TicketDestination.ExchangeDirect) {
                    packet.entry.exchangeAccountIdentity ?: exchangeInbox.currentAccountIdentity()
                } else {
                    null
                }
                activeUpload.value = TicketUploadProgress(packet.entry.packetId, 0L, packet.manifest.totalSizeBytes)
                val failure = try {
                    uploadFailure(packet, signedIn, unreachableFolders, effectiveAccount)
                } finally {
                    activeUpload.value = null
                }
                val next = if (failure == null) {
                    delivered++
                    Timber.i("Ticket packet delivered: ${packet.entry.packetId}")
                    packet.entry.copy(
                        state = TicketOutboxState.SENT,
                        failure = null,
                        exchangeAccountIdentity = effectiveAccount,
                    )
                } else {
                    if (failure in TicketOutboxEntry.USER_BLOCKED_FAILURES) blocked++
                    packet.entry.copy(
                        state = TicketOutboxState.WAITING,
                        failure = failure,
                        exchangeAccountIdentity = effectiveAccount,
                    )
                }
                store.update(packet, next)
            }
        }
        publish()
        val awaitingVerdict = entries.value.count {
            it.state == TicketOutboxState.SENT || it.state == TicketOutboxState.RECEIVED
        }
        TicketDeliveryReport(
            delivered = delivered,
            waiting = pending.size - delivered,
            blocked = blocked,
            awaitingVerdict = awaitingVerdict,
        )
    }

    override suspend fun syncStatuses(): Result<Unit> = locked {
        val sent = store.list().filter {
            it.entry.state == TicketOutboxState.SENT || it.entry.state == TicketOutboxState.RECEIVED
        }
        val unreachableFolders = mutableSetOf<Long>()
        var deferredFailure: Throwable? = null
        var logFailure = true
        val outcome = runCatching<Unit> {
            val viaDrive = sent.filter { it.entry.destination == TicketDestination.Drive }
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
        publish()
        outcome
    }

    override suspend fun loadProjects(destination: TicketDestination): List<TicketProject>? = withContext(io) {
        runCatching {
            when (destination) {
                TicketDestination.Drive -> if (inbox.ensureSignedIn()) {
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

    override suspend fun discard(packetId: String) = locked {
        store.delete(packetId)
        publish()
    }

    override suspend fun refreshOutbox() = locked { publish() }

    private fun applyVerdict(packet: StagedTicketPacket, verdict: TicketInboxVerdict) {
        when (verdict) {
            TicketInboxVerdict.Received ->
                if (packet.entry.state != TicketOutboxState.RECEIVED) {
                    store.update(packet, packet.entry.copy(state = TicketOutboxState.RECEIVED))
                }
            is TicketInboxVerdict.Done -> store.update(
                packet,
                packet.entry.copy(state = TicketOutboxState.PROCESSED, tickets = verdict.result.tickets)
            )
            is TicketInboxVerdict.Failed -> store.update(
                packet,
                packet.entry.copy(state = TicketOutboxState.FAILED, failure = refusalLine(verdict))
            )
            TicketInboxVerdict.Pending -> Unit
        }
    }

    private suspend fun uploadFailure(
        packet: StagedTicketPacket,
        driveSignedIn: Boolean,
        unreachableFolders: MutableMap<Long, String>,
        accountIdentity: String?,
    ): String? {
        return when (val destination = packet.entry.destination) {
            TicketDestination.Drive ->
                if (driveSignedIn) {
                    attemptUpload { inbox.upload(packet.folder, packet.manifest) }
                } else {
                    TicketOutboxEntry.NOT_SIGNED_IN_FAILURE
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

    override suspend fun lastDestination(): TicketDestination? = locked {
        store.readLastDestination()
    }

    override suspend fun saveLastDestination(destination: TicketDestination) = locked {
        runCatching { store.writeLastDestination(destination) }
            .onFailure { error ->
                error.rethrowIfCancellation()
                Timber.w(error, "Could not save ticket composer destination")
            }
        Unit
    }

    private suspend fun <T> locked(block: suspend () -> T): T = withContext(io) { mutex.withLock { block() } }
}
