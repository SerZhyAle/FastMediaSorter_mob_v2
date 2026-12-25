package com.sza.fastmediasorter.ui.settings.ticket.helpers

import android.content.Context
import android.text.format.Formatter
import androidx.annotation.StringRes
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.model.ticket.TicketDestination
import com.sza.fastmediasorter.domain.model.ticket.TicketDirectFailureCodes
import com.sza.fastmediasorter.domain.model.ticket.TicketOutboxEntry
import com.sza.fastmediasorter.domain.model.ticket.TicketOutboxState
import com.sza.fastmediasorter.domain.model.ticket.TicketProject
import com.sza.fastmediasorter.domain.ticket.TicketUploadProgress

/**
 * S5024 / S5555 / S5601: human-readable status, refusal, and triage formatting for ticket outbox rows.
 *
 * The stored failure text is `<reason>: <detail>` with a reason name of INBOX-PACKET 4 first. The PC's detail is
 * English wire text that often repeats that name, so only the leading name (and safe duplicate target) is read.
 */
class TicketRefusalTextManager(private val context: Context) {

    fun line(failure: String?): String = context.getString(reasonRes(failure))

    fun directWaitingLine(failure: String?): String = context.getString(directWaitingRes(failure))

    /** S5601: formats an outbox row subtitle; QUEUED says sending when online and waits on network only offline. */
    fun stateLine(
        entry: TicketOutboxEntry,
        upload: TicketUploadProgress? = null,
        projects: List<TicketProject>? = null,
        networkAvailable: Boolean = true,
    ): String {
        val active = upload?.takeIf { it.packetId == entry.packetId }
        if (active != null) {
            return if (active.totalBytes > 0L) {
                context.getString(
                    R.string.ticket_inbox_state_sending_progress,
                    Formatter.formatShortFileSize(context, active.sentBytes),
                    Formatter.formatShortFileSize(context, active.totalBytes),
                )
            } else {
                context.getString(R.string.ticket_inbox_state_sending)
            }
        }
        return when (entry.state) {
            TicketOutboxState.QUEUED -> context.getString(queuedStateRes(networkAvailable))
            TicketOutboxState.WAITING -> waitingStateLine(entry)
            TicketOutboxState.SENT -> sentStateLine(entry)
            TicketOutboxState.RECEIVED -> context.getString(R.string.ticket_inbox_state_direct_received)
            TicketOutboxState.PROCESSED -> processedStateLine(entry, projects)
            TicketOutboxState.FAILED -> failedStateLine(entry.failure, projects)
        }
    }

    private fun waitingStateLine(entry: TicketOutboxEntry): String = when (entry.destination) {
        TicketDestination.Drive -> driveWaitingLine(entry)
        is TicketDestination.Folder ->
            context.getString(R.string.ticket_inbox_state_folder_waiting, entry.failure.orEmpty())
        TicketDestination.ExchangeDirect ->
            context.getString(
                R.string.ticket_inbox_state_direct_waiting,
                directWaitingLine(entry.failure),
            )
    }

    private fun driveWaitingLine(entry: TicketOutboxEntry): String = when {
        entry.needsDriveAccess -> context.getString(R.string.ticket_inbox_state_needs_access)
        entry.failure == TicketOutboxEntry.DRIVE_ROUTE_UNAVAILABLE_FAILURE ->
            context.getString(R.string.ticket_inbox_state_drive_unavailable)
        else -> context.getString(R.string.ticket_inbox_state_waiting, entry.failure.orEmpty())
    }

    private fun sentStateLine(entry: TicketOutboxEntry): String = when (entry.destination) {
        TicketDestination.Drive ->
            if (entry.isAwaitingVerdict) {
                context.getString(R.string.ticket_inbox_state_sent)
            } else {
                context.getString(R.string.ticket_inbox_state_drive_no_answer)
            }
        is TicketDestination.Folder -> context.getString(R.string.ticket_inbox_state_folder_sent)
        TicketDestination.ExchangeDirect -> context.getString(R.string.ticket_inbox_state_direct_sent)
    }

    /** S5555: formats a FAILED row subtitle, including parsed duplicate target or NotFound guidance. */
    fun failedStateLine(failure: String?, projects: List<TicketProject>? = null): String {
        val duplicateTarget = if (isAlreadyFiled(failure)) parseDuplicateTarget(failure) else null
        return when {
            duplicateTarget != null -> {
                val label = "${projectDisplayName(duplicateTarget.first, projects)} ${duplicateTarget.second}"
                context.getString(R.string.ticket_inbox_refusal_already_filed_as, label)
            }
            isAlreadyFiled(failure) -> context.getString(R.string.ticket_inbox_refusal_already_filed)
            reasonName(failure) == TicketDirectFailureCodes.PACKET_NOT_FOUND ->
                context.getString(R.string.ticket_inbox_refusal_not_found)
            else -> context.getString(R.string.ticket_inbox_state_failed, line(failure))
        }
    }

    /** S5555: formats a PROCESSED row subtitle with clean project names or explicit triage wording. */
    fun processedStateLine(entry: TicketOutboxEntry, projects: List<TicketProject>? = null): String {
        val parsed = parseTicketRefs(entry.tickets, entry.project)
        return if (parsed.isNotEmpty() && parsed.all { it.isTriage }) {
            context.getString(
                R.string.ticket_inbox_state_processed_triage,
                parsed.joinToString(", ") { it.id },
            )
        } else {
            context.getString(
                R.string.ticket_inbox_state_processed,
                formatParsedTickets(parsed, projects),
            )
        }
    }

    /** S5555: formats `<project> <key>` labels for duplicate-already-filed prompts. */
    fun formatTicketList(
        tickets: List<String>,
        requestedProject: String?,
        projects: List<TicketProject>? = null,
    ): String = formatParsedTickets(parseTicketRefs(tickets, requestedProject), projects)

    private fun formatParsedTickets(
        parsed: List<ParsedTicketRef>,
        projects: List<TicketProject>?,
    ): String {
        val triageLabel = context.getString(R.string.ticket_inbox_triage_label)
        return parsed.joinToString(", ") { ref ->
            when {
                ref.isTriage -> "$triageLabel (${ref.id})"
                ref.projectKey != null -> "${projectDisplayName(ref.projectKey, projects)} ${ref.id}"
                else -> ref.id
            }
        }
    }

    private fun parseTicketRefs(
        tickets: List<String>,
        requestedProject: String?,
    ): List<ParsedTicketRef> = tickets.map { raw ->
        val colon = raw.indexOf(':')
        if (colon > 0 && colon < raw.lastIndex) {
            val projKey = raw.substring(0, colon)
            val id = raw.substring(colon + 1)
            val isTriage = projKey == TRIAGE_PROJECT_KEY && requestedProject != TRIAGE_PROJECT_KEY
            ParsedTicketRef(projectKey = projKey, id = id, isTriage = isTriage)
        } else {
            ParsedTicketRef(projectKey = null, id = raw, isTriage = false)
        }
    }

    private data class ParsedTicketRef(val projectKey: String?, val id: String, val isTriage: Boolean)

    companion object {
        private const val TRIAGE_PROJECT_KEY = "canon"
        private val LEADING_NAME = Regex("^[A-Za-z]+")
        private val DUPLICATE_PROJECT = Regex("the capture of ([a-z][a-z0-9-]*) was refused", RegexOption.IGNORE_CASE)
        private val DUPLICATE_ID = Regex("\\(id ([A-Za-z0-9_-]+)\\)")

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
        private val ALREADY_FILED = setOf("DedupHit", "DuplicateActiveRecord")

        // Receiver-side filing failures of item FD: the packet was fine, the PC could not file it this time.
        private val FILING = setOf("CaptureFailed", "RetryCeiling")

        fun reasonName(failure: String?): String =
            failure?.let { LEADING_NAME.find(it.trimStart())?.value }.orEmpty()

        fun isAlreadyFiled(failure: String?): Boolean = reasonName(failure) in ALREADY_FILED

        fun parseDuplicateTarget(failure: String?): Pair<String, String>? {
            if (failure.isNullOrBlank()) return null
            val project = DUPLICATE_PROJECT.find(failure)?.groupValues?.getOrNull(1)
            val ticketId = DUPLICATE_ID.find(failure)?.groupValues?.getOrNull(1)
            return if (project != null && ticketId != null) project to ticketId else null
        }

        fun projectDisplayName(projectKey: String, projects: List<TicketProject>?): String =
            projects?.firstOrNull { it.key == projectKey }?.name?.trim()?.ifEmpty { null } ?: projectKey

        @StringRes
        fun reasonRes(failure: String?): Int = when (reasonName(failure)) {
            in DAMAGED -> R.string.ticket_inbox_refusal_damaged
            in TOO_BIG -> R.string.ticket_inbox_refusal_too_big
            in VERSION -> R.string.ticket_inbox_refusal_version
            in ALREADY_FILED -> R.string.ticket_inbox_refusal_already_filed
            in FILING -> R.string.ticket_inbox_refusal_filing
            TicketDirectFailureCodes.PACKET_NOT_FOUND -> R.string.ticket_inbox_refusal_not_found
            "FileMissing" -> R.string.ticket_inbox_refusal_incomplete
            "TextInvalid" -> R.string.ticket_inbox_refusal_empty
            "FileNameUnsafe" -> R.string.ticket_inbox_refusal_file_name
            "ProjectKeyInvalid" -> R.string.ticket_inbox_refusal_project
            "PacketExpired" -> R.string.ticket_inbox_refusal_expired
            else -> R.string.ticket_inbox_refusal_generic
        }

        @StringRes
        fun queuedStateRes(networkAvailable: Boolean): Int =
            if (networkAvailable) {
                R.string.ticket_inbox_state_sending
            } else {
                R.string.ticket_inbox_state_queued
            }

        @StringRes
        fun directWaitingRes(failure: String?): Int = when (failure) {
            TicketDirectFailureCodes.NO_RECEIVER -> R.string.ticket_inbox_direct_reason_no_receiver
            TicketDirectFailureCodes.LIMIT_REACHED -> R.string.ticket_inbox_direct_reason_limit_reached
            TicketDirectFailureCodes.CAPACITY -> R.string.ticket_inbox_direct_reason_capacity
            TicketDirectFailureCodes.NOT_SUPPORTED -> R.string.ticket_inbox_direct_reason_not_supported
            TicketDirectFailureCodes.GUEST -> R.string.ticket_inbox_direct_reason_guest
            TicketDirectFailureCodes.NOT_ACCEPTED -> R.string.ticket_inbox_direct_reason_not_accepted
            else -> R.string.ticket_inbox_direct_reason_unavailable
        }
    }
}
