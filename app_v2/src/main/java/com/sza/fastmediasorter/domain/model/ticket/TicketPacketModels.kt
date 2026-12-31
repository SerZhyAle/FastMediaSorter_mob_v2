package com.sza.fastmediasorter.domain.model.ticket

import java.io.IOException
import java.util.Locale

/**
 * S4554: the phone-ticket transport packet, INBOX-PACKET format version 1 (canon S0045).
 *
 * The envelope is the DEVICE-EXCHANGE Drive packet (`schemaVersion` 2) with `payloadKind` TICKET;
 * the PC reader refuses every member shape outside section 2.1 of the format by name.
 */

/** The five attachment roles of INBOX-PACKET 2.1; [wire] is the manifest spelling. */
enum class TicketAttachmentRole(val wire: String) {
    TEXT("text"),
    VOICE("voice"),
    SCREENSHOT("screenshot"),
    LOG("log"),
    OTHER("other");

    companion object {
        private val AUDIO_EXTENSIONS = setOf(
            "m4a",
            "mp3",
            "wav",
            "ogg",
            "oga",
            "opus",
            "aac",
            "flac",
            "amr",
            "3gp",
            "3gpp",
            "webm",
        )

        fun fromMimeType(mimeType: String, name: String): TicketAttachmentRole {
            val extension = name.substringAfterLast('.', missingDelimiterValue = "").lowercase(Locale.ROOT)
            return when {
                mimeType.startsWith("image/") -> SCREENSHOT
                mimeType.startsWith("audio/") -> VOICE
                mimeType.startsWith("text/") || name.endsWith(".log", ignoreCase = true) -> LOG
                !mimeType.startsWith("video/") && extension in AUDIO_EXTENSIONS -> VOICE
                else -> OTHER
            }
        }
    }
}

/** One payload file; [sha256] is lower-case hex over the file's bytes. */
data class TicketPacketFile(
    val name: String,
    val size: Long,
    val sha256: String,
    val mimeType: String,
    val role: TicketAttachmentRole?
)

/** `manifest.json` of a ticket packet, the commit marker written after every payload file. */
data class TicketPacketManifest(
    val packetId: String,
    val createdAtEpochMs: Long,
    val senderDeviceName: String,
    val senderDeviceId: String?,
    val targetDeviceName: String?,
    val files: List<TicketPacketFile>,
    val project: String?,
    val projects: List<String> = emptyList(),
    val text: String?,
    val status: String = STATUS_PENDING,
    val ttlSeconds: Long = DEFAULT_TTL_SECONDS
) {
    val fileNames: List<String> get() = files.map { it.name }
    val totalSizeBytes: Long get() = files.sumOf { it.size }

    companion object {
        const val SCHEMA_VERSION: Int = 2
        const val PAYLOAD_KIND: String = "TICKET"
        const val STATUS_PENDING: String = "PENDING"
        const val MANIFEST_FILE_NAME: String = "manifest.json"
        const val TEXT_FILE_NAME: String = "text.md"
        const val DEFAULT_TTL_SECONDS: Long = 604_800L
        const val MAX_FILES: Int = 50
        const val MAX_TOTAL_BYTES: Long = 200L * 1024L * 1024L

        private val packetIdGrammar = Regex("^[A-Za-z0-9_-]{1,64}$")
        private val projectKeyGrammar = Regex("^[a-z][a-z0-9-]*$")

        fun isValidPacketId(id: String): Boolean = packetIdGrammar.matches(id)

        fun isValidProjectKey(key: String): Boolean = projectKeyGrammar.matches(key)

        /** The base-name rule of INBOX-PACKET 2.1; the reader refuses anything else as `FileNameUnsafe`. */
        fun isSafeFileName(name: String): Boolean =
            name.isNotEmpty() && name != "." && name != ".." &&
                !name.equals(MANIFEST_FILE_NAME, ignoreCase = true) &&
                name.none { it == '/' || it == '\\' || it.isISOControl() || it in WINDOWS_RESERVED }

        // Drive for desktop mirrors the folder onto NTFS, where these characters cannot exist in a name.
        private const val WINDOWS_RESERVED = ":*?\"<>|"
    }
}

/** One entry of `projects.json`, the picker list the PC publishes into the inbox root. */
data class TicketProject(val key: String, val name: String)

/** `result.json` of a packet the PC moved to `done/`. */
data class TicketPacketResult(val tickets: List<String>, val verdict: String?)

/** `reason.json` of a packet the PC moved to `failed/`; [error] is a reason name of INBOX-PACKET 4. */
data class TicketPacketRefusal(val error: String, val detail: String?)

/** Where a locally queued packet stands; [WAITING] is a failed attempt on any destination, retried later. */
enum class TicketOutboxState {
    QUEUED,
    WAITING,
    SENT,
    RECEIVED,
    PROCESSED,
    FAILED
}

/** S4663: which surface staged the packet; phone-only routing state, never serialized into the manifest. */
enum class TicketOrigin { FEEDBACK, TICKET }

/**
 * S4806: where a packet is delivered. Named explicitly because a missing resource id means the Drive
 * inbox (S4554), so a further transport stored as one more id value would be misrouted to Drive by
 * every reader that predates it.
 */
sealed interface TicketDestination {
    /** The Drive inbox, the S4554 destination. */
    data object Drive : TicketDestination

    /** A resource whose root holds the inbox spools (S4573). */
    data class Folder(val resourceId: Long) : TicketDestination

    /** The account's exchange server, received by the person's computer. */
    data object ExchangeDirect : TicketDestination
}

/** One packet of the phone outbox as the composer lists it; [destination] is where it is delivered. */
data class TicketOutboxEntry(
    val packetId: String,
    val createdAtEpochMs: Long,
    val title: String,
    val project: String?,
    val state: TicketOutboxState,
    val tickets: List<String> = emptyList(),
    val failure: String? = null,
    val destination: TicketDestination = TicketDestination.Drive,
    // A state.json without the key predates the composer, and every such packet is the feedback form's.
    val origin: TicketOrigin = TicketOrigin.FEEDBACK,
    /** S5555: exchange account identity pinned at staging/upload so account switches never reroute a note. */
    val exchangeAccountIdentity: String? = null,
) {
    /** The folder resource this packet is bound for, null for every other destination. */
    val inboxResourceId: Long?
        get() = (destination as? TicketDestination.Folder)?.resourceId

    /** S4765: a Drive packet stopped only because the silent sign-in found no usable Drive grant. */
    val needsDriveAccess: Boolean
        get() = state == TicketOutboxState.WAITING &&
            destination == TicketDestination.Drive &&
            failure == NOT_SIGNED_IN_FAILURE

    /** S5555: waiting on a user fix (consent, size/limit, account switch), so automatic polling will not help. */
    val isUserBlocked: Boolean
        get() = state == TicketOutboxState.WAITING && failure in USER_BLOCKED_FAILURES

    /** FMSAND-5828: the computer's answer can still arrive, so reading it again is worth a network call. */
    val isAwaitingVerdict: Boolean
        get() = isDelivered && failure != DRIVE_ROUTE_UNAVAILABLE_FAILURE

    /** FMSAND-5828: nothing more happens to the packet by itself, so its row is history the user may clear. */
    val isFinished: Boolean
        get() = state == TicketOutboxState.PROCESSED ||
            state == TicketOutboxState.FAILED ||
            (isDelivered && !isAwaitingVerdict)

    private val isDelivered: Boolean
        get() = state == TicketOutboxState.SENT || state == TicketOutboxState.RECEIVED

    companion object {
        // Persisted in state.json, so the text is part of the on-disk format and must not be reworded.
        const val NOT_SIGNED_IN_FAILURE = "Google Drive is not signed in"

        /**
         * FMSAND-5828: this edition cannot see the computer's inbox on Drive. On a waiting packet nothing was
         * sent; on a sent one an earlier edition delivered it and only the answer is out of reach.
         * Persisted like the text above, so it must not be reworded.
         */
        const val DRIVE_ROUTE_UNAVAILABLE_FAILURE = "drive-route-unavailable"

        // S4909: only user action (Drive grant, another destination, a smaller packet, another account) clears these.
        val USER_BLOCKED_FAILURES = setOf(
            NOT_SIGNED_IN_FAILURE,
            DRIVE_ROUTE_UNAVAILABLE_FAILURE,
            TicketDirectFailureCodes.LIMIT_REACHED,
            TicketDirectFailureCodes.GUEST,
            TicketDirectFailureCodes.NOT_SUPPORTED,
        )
    }
}

/** S4806: typed failure tokens stored on [TicketOutboxEntry.failure] for direct exchange delivery. */
object TicketDirectFailureCodes {
    const val NO_RECEIVER = "no-receiver"
    const val LIMIT_REACHED = "limit-reached"
    const val CAPACITY = "capacity"
    const val NOT_SUPPORTED = "not-supported"
    const val GUEST = "guest"
    const val UNAVAILABLE = "unavailable"
    const val NOT_ACCEPTED = "not-accepted"
    const val PACKET_NOT_FOUND = "PacketNotFound"
}

/** S5553: the draft exceeds INBOX-PACKET limits (200 MiB or 50 files) and must not be staged. */
sealed class TicketPacketLimitException(message: String) : IOException(message) {
    class TooLarge(
        val totalBytes: Long,
        val maxBytes: Long = TicketPacketManifest.MAX_TOTAL_BYTES,
    ) : TicketPacketLimitException("packet exceeds $maxBytes bytes ($totalBytes bytes)") {
        val maxMb: Int get() = (maxBytes / BYTES_PER_MIB).toInt()
        val excessMb: Int
            get() {
                val excess = (totalBytes - maxBytes).coerceAtLeast(1L)
                return ((excess + BYTES_PER_MIB - 1L) / BYTES_PER_MIB).toInt()
            }
    }

    class TooManyFiles(
        val fileCount: Int,
        val maxFiles: Int = TicketPacketManifest.MAX_FILES,
    ) : TicketPacketLimitException("packet exceeds $maxFiles files ($fileCount files)") {
        val excessFiles: Int get() = (fileCount - maxFiles).coerceAtLeast(1)
    }

    companion object {
        private const val BYTES_PER_MIB = 1024L * 1024L
    }
}
