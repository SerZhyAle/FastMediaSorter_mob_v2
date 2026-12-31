package com.sza.fastmediasorter.domain.ticket

import com.sza.fastmediasorter.domain.model.ticket.TicketAttachmentRole
import com.sza.fastmediasorter.domain.model.ticket.TicketDestination
import com.sza.fastmediasorter.domain.model.ticket.TicketOrigin
import com.sza.fastmediasorter.domain.model.ticket.TicketOutboxEntry
import com.sza.fastmediasorter.domain.model.ticket.TicketProject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** S4554: one attachment the composer picked; [uri] is opened by the data layer, never parsed here. */
data class TicketAttachmentSource(
    val uri: String,
    val displayName: String,
    val mimeType: String,
    val role: TicketAttachmentRole,
    /** S5361: known only for an archive the app built itself, so the form can say how big it is. */
    val sizeBytes: Long? = null
)

/** S4554: what the owner composed - text, attachments and the target project, null for triage. */
data class TicketDraft(
    val text: String,
    val project: String?,
    val attachments: List<TicketAttachmentSource>,
    /** S4806: where the packet is delivered; Drive unless the surface chose a folder or the direct channel. */
    val destination: TicketDestination = TicketDestination.Drive,
    /** S4663: the surface that stages the draft; the feedback channel passes its own explicitly. */
    val origin: TicketOrigin = TicketOrigin.TICKET,
    /** S5555: exchange account identity captured for direct delivery so later account switches keep routing. */
    val exchangeAccountIdentity: String? = null,
)

/**
 * S4554: one delivery pass - how many packets reached Drive and how many still wait.
 *
 * [blocked] (S4909) is the part of [waiting] that no timed retry can deliver, because it needs a user action.
 */
data class TicketDeliveryReport(
    val delivered: Int,
    val waiting: Int,
    val blocked: Int = 0,
    val awaitingVerdict: Int = 0,
)

/** S5555: live byte progress while a staged packet is being uploaded. */
data class TicketUploadProgress(val packetId: String, val sentBytes: Long, val totalBytes: Long)

/** S5090: locally recovered text, routing and cached attachment copies from an outbox packet. */
data class RestoredTicketDraft(
    val packetId: String,
    val text: String,
    val project: String?,
    val destination: TicketDestination,
    val attachments: List<TicketAttachmentSource>
)

/**
 * S4554: the phone half of the SZA ticket inbox (INBOX-PACKET v1).
 *
 * A packet is staged locally whole before any network call, so filing a ticket never depends on
 * connectivity; delivery and the read-back of the PC's verdict are separate passes the worker runs.
 */
interface TicketInboxRepository {

    val outbox: StateFlow<List<TicketOutboxEntry>>

    /** S5555: current active packet upload progress, or null while no packet is streaming. */
    val uploadProgress: StateFlow<TicketUploadProgress?>
        get() = NO_ACTIVE_UPLOAD

    /** Stage [draft] as a complete packet in the local outbox; returns its packetId. */
    suspend fun stage(draft: TicketDraft): Result<String>

    /** S5555: returns a matching non-failed outbox entry for [draft], or null when none matches. */
    suspend fun findDuplicate(draft: TicketDraft): TicketOutboxEntry? = null

    /** Re-stage an existing outbox packet under a fresh packetId and queue delivery. */
    suspend fun resend(packetId: String): Result<String>

    /** Read the staged text, routing and copied attachments of [packetId] for form restoration. */
    suspend fun restore(packetId: String): Result<RestoredTicketDraft>

    /** Upload every queued or waiting packet into the inbox's `new/` folder. */
    suspend fun deliverQueued(): TicketDeliveryReport

    /** Read `done/` and `failed/` for every sent packet. */
    suspend fun syncStatuses(): Result<Unit>

    /** The published project list for [destination], or null when missing, stale or unreadable. */
    suspend fun loadProjects(destination: TicketDestination = TicketDestination.Drive): List<TicketProject>?

    /** Drop one packet from the local outbox; the Drive copy, if any, stays the PC's audit trail. */
    suspend fun discard(packetId: String)

    /** Drop several packets in one pass; each follows the [discard] contract. */
    suspend fun discardAll(packetIds: List<String>) = packetIds.forEach { discard(it) }

    /** Ask for a delivery pass on the next connectivity; a no-op when one is already scheduled. */
    fun scheduleDelivery()

    /** Re-read the outbox folder into [outbox]. */
    suspend fun refreshOutbox()

    /** S5554: the destination last selected or sent from the composer, or null if none was saved. */
    suspend fun lastDestination(): TicketDestination? = null

    /** S5554: remember the destination the user chose in the composer. */
    suspend fun saveLastDestination(destination: TicketDestination) = Unit

    private companion object {
        private val noActiveUpload = MutableStateFlow<TicketUploadProgress?>(null)
        val NO_ACTIVE_UPLOAD: StateFlow<TicketUploadProgress?> = noActiveUpload.asStateFlow()
    }
}
