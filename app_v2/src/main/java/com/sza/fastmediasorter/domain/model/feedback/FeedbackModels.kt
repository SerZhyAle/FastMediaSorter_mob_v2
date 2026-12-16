package com.sza.fastmediasorter.domain.model.feedback

import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.ticket.TicketDestination
import com.sza.fastmediasorter.domain.model.ticket.TicketOutboxEntry
import com.sza.fastmediasorter.domain.repository.TicketDirectChannelStatus

/** S4573: one folder the feedback can be delivered into; [viaExchange] = reached through the exchange server. */
data class FeedbackFolder(val resourceId: Long, val name: String, val viaExchange: Boolean)

/**
 * S4573: what the form's folder selector shows. The writable-folder list is also what the ticket
 * composer's destination selector offers (S4663), while [selectedId], [directSelected] and [lastPacket]
 * stay the feedback form's own state. [available] is true when network folders or [directAvailable] is true;
 * [lastPacket] is the newest packet this form sent to the selected destination.
 */
data class FeedbackFolderChoice(
    val available: Boolean = false,
    val folders: List<FeedbackFolder> = emptyList(),
    val selectedId: Long? = null,
    val directAvailable: Boolean = false,
    val directSelected: Boolean = false,
    val lastPacket: TicketOutboxEntry? = null,
    val directStatus: TicketDirectChannelStatus = TicketDirectChannelStatus.NotConfigured
) {
    /** S5554: true when an exchange ticket account is configured even if no receiver is online yet. */
    val directConfigured: Boolean
        get() = directStatus !is TicketDirectChannelStatus.NotConfigured

    /** S5554: true while at least one ticket-inbox computer on the account is ready to receive. */
    val directReady: Boolean
        get() = directStatus is TicketDirectChannelStatus.Ready

    /** S5554: display names of ready ticket-inbox computers on the exchange account. */
    val directReceiverNames: List<String>
        get() = (directStatus as? TicketDirectChannelStatus.Ready)?.receiverNames.orEmpty()

    /** S4806: the active feedback destination, or null for "None - Send to.. only". */
    val selectedDestination: TicketDestination?
        get() = when {
            directSelected -> TicketDestination.ExchangeDirect
            selectedId != null -> TicketDestination.Folder(selectedId)
            else -> null
        }
}

/** S4573: the outcome of Send - the queued packet, if a folder was chosen, and the settings Send to.. needs. */
data class FeedbackSendResult(val packetId: String?, val settings: AppSettings)
