package com.sza.fastmediasorter.data.ticket

import android.content.Context
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.domain.model.ticket.TicketDestination
import com.sza.fastmediasorter.domain.model.ticket.TicketOutboxEntry
import com.sza.fastmediasorter.domain.model.ticket.TicketOutboxState
import com.sza.fastmediasorter.domain.model.ticket.TicketProject
import com.sza.fastmediasorter.domain.ticket.RestoredTicketDraft
import com.sza.fastmediasorter.domain.ticket.TicketDeliveryReport
import com.sza.fastmediasorter.domain.ticket.TicketDraft
import com.sza.fastmediasorter.domain.ticket.TicketInboxRepository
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
    @IoDispatcher private val io: CoroutineDispatcher
) : TicketInboxRepository {

    private val mutex = Mutex()
    private val entries = MutableStateFlow<List<TicketOutboxEntry>>(emptyList())

    override val outbox: StateFlow<List<TicketOutboxEntry>> = entries.asStateFlow()

    override suspend fun stage(draft: TicketDraft): Result<String> = locked {
        runCatching { store.stage(draft).manifest.packetId }
            .onFailure { it.rethrowIfCancellation() }
            .onSuccess { TicketInboxDeliveryWorker.enqueue(context) }
            .also { publish() }
    }

    override suspend fun resend(packetId: String): Result<String> = locked {
        runCatching { store.restage(packetId).manifest.packetId }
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
                inbox.ensureSignedIn()
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.w(e, "Ticket inbox sign-in check failed, packets stay queued")
                false
            }
            pending.forEach { packet ->
                val failure = uploadFailure(packet, signedIn)
                val next = if (failure == null) {
                    delivered++
                    Timber.i("Ticket packet delivered: ${packet.entry.packetId}")
                    packet.entry.copy(state = TicketOutboxState.SENT, failure = null)
                } else {
                    if (failure in USER_BLOCKED_FAILURES) blocked++
                    packet.entry.copy(state = TicketOutboxState.WAITING, failure = failure)
                }
                store.update(packet, next)
            }
        }
        publish()
        TicketDeliveryReport(delivered = delivered, waiting = pending.size - delivered, blocked = blocked)
    }

    override suspend fun syncStatuses(): Result<Unit> = locked {
        val sent = store.list().filter { it.entry.state == TicketOutboxState.SENT }
        val outcome = runCatching {
            val viaDrive = sent.filter { it.entry.destination == TicketDestination.Drive }
            sent.forEach { packet ->
                when (val destination = packet.entry.destination) {
                    is TicketDestination.Folder ->
                        applyVerdict(packet, folderInbox.readVerdict(destination.resourceId, packet.entry.packetId))
                    // Drive is read below after its sign-in check; the direct channel has no reader yet.
                    TicketDestination.Drive, TicketDestination.ExchangeDirect -> Unit
                }
            }
            if (viaDrive.isNotEmpty() && !inbox.ensureSignedIn()) {
                throw IOException(TicketOutboxEntry.NOT_SIGNED_IN_FAILURE)
            }
            viaDrive.forEach { packet -> applyVerdict(packet, inbox.readVerdict(packet.entry.packetId)) }
        }.onFailure {
            it.rethrowIfCancellation()
            Timber.w(it, "Ticket inbox status read failed")
        }
        publish()
        outcome
    }

    override suspend fun loadProjects(): List<TicketProject>? = withContext(io) {
        runCatching { if (inbox.ensureSignedIn()) inbox.readProjects() else null }
            .onFailure {
                it.rethrowIfCancellation()
                Timber.w(it, "Ticket inbox projects.json unreadable")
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

    private suspend fun uploadFailure(packet: StagedTicketPacket, driveSignedIn: Boolean): String? {
        return when (val destination = packet.entry.destination) {
            TicketDestination.Drive ->
                if (driveSignedIn) {
                    attemptUpload { inbox.upload(packet.folder, packet.manifest) }
                } else {
                    TicketOutboxEntry.NOT_SIGNED_IN_FAILURE
                }
            is TicketDestination.Folder ->
                attemptUpload { folderInbox.upload(destination.resourceId, packet.folder, packet.manifest) }
            TicketDestination.ExchangeDirect -> DIRECT_CHANNEL_UNAVAILABLE
        }
    }

    private suspend fun attemptUpload(upload: suspend () -> Unit): String? = try {
        upload()
        null
    } catch (error: IOException) {
        Timber.w(error, "Ticket packet upload failed")
        error.message ?: error.javaClass.simpleName
    }

    private fun refusalLine(verdict: TicketInboxVerdict.Failed): String =
        listOfNotNull(verdict.refusal.error, verdict.refusal.detail).joinToString(": ")

    private fun publish() {
        entries.value = store.list().map { it.entry }
    }

    private suspend fun <T> locked(block: suspend () -> T): T = withContext(io) { mutex.withLock { block() } }

    private companion object {
        const val DIRECT_CHANNEL_UNAVAILABLE = "Direct channel is not available in this build"

        // S4909: only a Drive grant or a different build clears these, so a timed retry would just burn attempts.
        val USER_BLOCKED_FAILURES = setOf(TicketOutboxEntry.NOT_SIGNED_IN_FAILURE, DIRECT_CHANNEL_UNAVAILABLE)
    }
}
