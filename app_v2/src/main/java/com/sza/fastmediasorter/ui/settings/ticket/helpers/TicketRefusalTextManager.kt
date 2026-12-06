package com.sza.fastmediasorter.ui.settings.ticket.helpers

import android.content.Context
import androidx.annotation.StringRes
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.model.ticket.TicketDirectFailureCodes

/**
 * S5024: the one plain line shown for a ticket packet the PC refused.
 *
 * The stored failure text is `<reason>: <detail>` with a reason name of INBOX-PACKET 4 first. The PC's detail is
 * English wire text that often repeats that name, so only the leading name is read and the text is never shown.
 * A name this build has not learned gets the generic line, which is the contract's own fallback.
 */
class TicketRefusalTextManager(private val context: Context) {

    fun line(failure: String?): String = context.getString(reasonRes(failure))

    fun directWaitingLine(failure: String?): String = context.getString(directWaitingRes(failure))

    companion object {
        private val LEADING_NAME = Regex("^[A-Za-z]+")

        private val DAMAGED = setOf(
            "FolderMissing",
            "ManifestMissing",
            "ManifestInvalidJson",
            "FilesMemberMissing",
            "FileSizeMismatch",
            "FileHashMismatch",
            "UnexpectedFile",
            "TotalSizeMismatch",
            "FileNamesMismatch"
        )
        private val TOO_BIG = setOf("PacketTooLarge", "TooManyFiles")
        private val VERSION = setOf("SchemaVersionUnsupported", "PayloadKindNotTicket")

        // Receiver-side filing failures of item FD: the packet was fine, the PC could not file it this time.
        private val FILING = setOf("DedupHit", "DuplicateActiveRecord", "CaptureFailed", "RetryCeiling")

        @StringRes
        fun reasonRes(failure: String?): Int {
            val name = failure?.let { LEADING_NAME.find(it.trimStart())?.value }.orEmpty()
            return when (name) {
                in DAMAGED -> R.string.ticket_inbox_refusal_damaged
                in TOO_BIG -> R.string.ticket_inbox_refusal_too_big
                in VERSION -> R.string.ticket_inbox_refusal_version
                in FILING -> R.string.ticket_inbox_refusal_filing
                "FileMissing" -> R.string.ticket_inbox_refusal_incomplete
                "TextInvalid" -> R.string.ticket_inbox_refusal_empty
                "FileNameUnsafe" -> R.string.ticket_inbox_refusal_file_name
                "ProjectKeyInvalid" -> R.string.ticket_inbox_refusal_project
                "PacketExpired" -> R.string.ticket_inbox_refusal_expired
                else -> R.string.ticket_inbox_refusal_generic
            }
        }

        @StringRes
        fun directWaitingRes(failure: String?): Int = when (failure) {
            TicketDirectFailureCodes.NO_RECEIVER -> R.string.ticket_inbox_direct_reason_no_receiver
            TicketDirectFailureCodes.LIMIT_REACHED -> R.string.ticket_inbox_direct_reason_limit_reached
            TicketDirectFailureCodes.CAPACITY -> R.string.ticket_inbox_direct_reason_capacity
            TicketDirectFailureCodes.NOT_SUPPORTED -> R.string.ticket_inbox_direct_reason_not_supported
            TicketDirectFailureCodes.GUEST -> R.string.ticket_inbox_direct_reason_guest
            else -> R.string.ticket_inbox_direct_reason_unavailable
        }
    }
}
