package com.sza.fastmediasorter.domain.usecase.ticket

import com.sza.fastmediasorter.domain.model.ticket.TicketDestination
import com.sza.fastmediasorter.domain.model.ticket.TicketOutboxEntry
import com.sza.fastmediasorter.domain.model.ticket.TicketOutboxState
import com.sza.fastmediasorter.domain.model.ticket.TicketProject
import com.sza.fastmediasorter.domain.ticket.RestoredTicketDraft
import com.sza.fastmediasorter.domain.ticket.TicketDeliveryReport
import com.sza.fastmediasorter.domain.ticket.TicketDraft
import com.sza.fastmediasorter.domain.ticket.TicketInboxRepository
import com.sza.fastmediasorter.domain.ticket.TicketUploadProgress
import kotlinx.coroutines.flow.StateFlow
import javax.inject.Inject

/** S4554: stage a composed ticket in the outbox; delivery is the worker's. */
class FileTicketUseCase @Inject constructor(private val repository: TicketInboxRepository) {
    suspend operator fun invoke(draft: TicketDraft): Result<String> = repository.stage(draft)
}

/** S4554: one delivery pass, then a read-back of the PC's verdicts. */
class DeliverQueuedTicketsUseCase @Inject constructor(private val repository: TicketInboxRepository) {
    suspend operator fun invoke(): TicketDeliveryReport {
        val report = repository.deliverQueued()
        repository.syncStatuses()
        val awaitingVerdict = repository.outbox.value.count { it.isAwaitingVerdict }
        return report.copy(awaitingVerdict = awaitingVerdict)
    }
}

/** S4554: read `done/` and `failed/` for the sent packets. */
class SyncTicketInboxStatusUseCase @Inject constructor(private val repository: TicketInboxRepository) {
    suspend operator fun invoke(): Result<Unit> = repository.syncStatuses()
}

/** S4554: the published picker list for the destination; null means "free text, project null". */
class GetTicketProjectsUseCase @Inject constructor(private val repository: TicketInboxRepository) {
    suspend operator fun invoke(destination: TicketDestination = TicketDestination.Drive): List<TicketProject>? =
        repository.loadProjects(destination)?.sortedBy { platformPriority(it) }

    private fun platformPriority(project: TicketProject): Int {
        val text = "${project.key} ${project.name}".lowercase()
        return when {
            text.contains("android") || text.contains("_mob") || text.contains("mob_") -> 0
            text.contains("windows") || text.contains("_win") || text.contains("win_") -> 1
            else -> 2
        }
    }
}

/** S4554: the outbox as the composer lists it. */
class ObserveTicketOutboxUseCase @Inject constructor(private val repository: TicketInboxRepository) {
    operator fun invoke(): StateFlow<List<TicketOutboxEntry>> = repository.outbox

    fun uploadProgress(): StateFlow<TicketUploadProgress?> = repository.uploadProgress

    suspend fun discardAll(packetIds: List<String>) = repository.discardAll(packetIds)

    /** Re-read the outbox and ask for a delivery pass, which also reads the PC's verdicts. */
    suspend fun refresh() {
        repository.refreshOutbox()
        repository.scheduleDelivery()
    }

    /** S5555: checks active in-flight packets directly while the composer stays open on screen. */
    suspend fun pollInFlight() {
        val current = repository.outbox.value
        val hasPendingUpload = current.any { entry ->
            entry.state == TicketOutboxState.QUEUED ||
                (entry.state == TicketOutboxState.WAITING && !entry.isUserBlocked)
        }
        if (hasPendingUpload) {
            repository.deliverQueued()
        }
        val afterDelivery = repository.outbox.value
        val hasAwaitingVerdict = afterDelivery.any { it.isAwaitingVerdict }
        if (hasAwaitingVerdict) {
            repository.syncStatuses()
        }
    }

    suspend fun findDuplicate(draft: TicketDraft): TicketOutboxEntry? = repository.findDuplicate(draft)

    /** S5601: upload queued/waiting packets immediately without waiting for any running status sync. */
    suspend fun deliverQueued(): TicketDeliveryReport = repository.deliverQueued()

    suspend fun discard(packetId: String) = repository.discard(packetId)

    suspend fun resend(packetId: String): Result<String> = repository.resend(packetId)

    suspend fun restore(packetId: String): Result<RestoredTicketDraft> = repository.restore(packetId)

    /** S5554: read the last composer destination saved on this device, or null if none. */
    suspend fun lastDestination(): TicketDestination? = repository.lastDestination()

    /** S5554: persist the composer destination selected or sent on this device. */
    suspend fun saveLastDestination(destination: TicketDestination) = repository.saveLastDestination(destination)
}
