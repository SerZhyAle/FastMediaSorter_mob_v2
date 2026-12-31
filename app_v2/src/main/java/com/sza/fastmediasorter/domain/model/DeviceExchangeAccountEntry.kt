package com.sza.fastmediasorter.domain.model

import com.google.gson.JsonObject
import com.sza.core.exchange.directory.DeviceExchangeCircleRecord
import com.sza.fastmediasorter.core.security.PrivateDiagnosticValues
import com.sza.fastmediasorter.core.security.SecretMasker.REDACTED
import java.io.IOException
import java.util.Locale

/**
 * One account on one exchange server as this device holds it (contract DEVICE-EXCHANGE 5.2 and amendment
 * D). Every stream the client opens belongs to exactly one entry, so a device may hold several - two logins
 * on one server each with its own [deviceId] (S4156) - without any stream knowing about the others.
 */
data class DeviceExchangeAccountEntry(
    val host: String,
    val port: Int,
    val login: String,
    val deviceId: String,
    /** The leaf fingerprint the user accepted for a server the platform does not trust; null otherwise. */
    val pinnedCertificate: String?,
    /** Attach every new resource of this account without asking (item AD); off until the user turns it on. */
    val autoAttach: Boolean = false,
    /** The last `welcome.publicEndpoint`; offered as an address edit when it differs, never applied silently. */
    val publicEndpoint: String? = null,
    /** The device publishes and broadcasts through this entry; on at most one entry (item AC). */
    val outgoing: Boolean = false,
    /**
     * The enrollment that holds the current token declared `pin-v1` (17 item AG). Without it the server withholds
     * the access of a protected resource, so only a new enrollment - a sign-in again - can change it.
     */
    val pinCapable: Boolean = false,
    /** The last `welcome.features` or `enrolled.features`; null until this build has seen one (22 item BV). */
    val features: List<String>? = null,
    /** The last `accountKind` (19 item AO); null until this build has seen a `welcome` or `enrolled`. */
    val accountKind: String? = null,
    /**
     * The public-key fingerprint of [pinnedCertificate] (19 item AY), so a renewed leaf with the same key passes
     * with no prompt. Null without a pin, and on a pin saved before this build until a matching connect fills it.
     */
    val pinnedKey: String? = null,
    /**
     * The device syncs its notes through this entry (DEVICE-EXCHANGE 1.13 item FK): off by default, the person's
     * own act on each device, and on at most one entry, since notes are never merged across two servers.
     */
    val syncNotes: Boolean = false,
    /** The `serverVersion` of the last `welcome` or `enrolled`; null until this build has seen one that names it. */
    val serverVersion: String? = null,
    /**
     * The `deviceName` enrolled for this entry (DEVICE-EXCHANGE 1.44 section 68 item JA, DN-5).
     * Null on pre-upgrade entries so upgrading never silently renames or re-enrolls them.
     */
    val deviceName: String? = null,
    /** Epoch ms when this server last returned a valid response (`enroll`, `welcome`, or `directory`). */
    val lastAnsweredAtMs: Long? = null,
    /** Persisted when the server answered `hello` with `device-revoked`; cleared on re-enrollment. */
    val revoked: Boolean = false,
) {

    /** Host lower-cased, port and login compared case-insensitively (5.1); the device token is kept under it. */
    val identity: String
        get() = host.lowercase(Locale.ROOT) + ":" + port + "/" + login.lowercase(Locale.ROOT)

    /** True while the server has not revoked this device entry. */
    val isLive: Boolean
        get() = !revoked

    /** True when [otherHost] (case-insensitive) and [otherPort] match this entry's server endpoint. */
    fun sameServer(otherHost: String, otherPort: Int): Boolean =
        host.equals(otherHost, ignoreCase = true) && port == otherPort

    /** True when [other] points to the same exchange server host and port (login may differ). */
    fun sameServer(other: DeviceExchangeAccountEntry): Boolean = sameServer(other.host, other.port)

    /**
     * Whether producer actions - publish, broadcast with its relay upload, cast - may go through this entry (19 item
     * AO): never a `guest` account, which the server refuses them. Receiving stays open to a guest.
     */
    val mayProduce: Boolean
        get() = !revoked && accountKind != ACCOUNT_KIND_GUEST

    /**
     * Whether the clipboard actions may use this entry (22 items BV and CA): never a `guest` account, and only a
     * server that lists `clipboard`. Unknown values count as taking part - the action's own `welcome` decides.
     */
    val takesPartInClipboard: Boolean
        get() = !revoked && accountKind != ACCOUNT_KIND_GUEST && (features == null || FEATURE_CLIPBOARD in features)

    /**
     * The server keeps and delivers sealed content (27 item DP). Content goes through a server only when this holds;
     * unknown counts as not, since sending in clear to a server that cannot carry a box is the one thing forbidden.
     */
    val serverSeals: Boolean
        get() = features?.contains(FEATURE_SEALED) == true

    /**
     * Whether the notes sync may use this entry (DEVICE-EXCHANGE 1.13 item FI): never a `guest` account, and only a
     * server that lists both `notes` and `sealed`, since notes never travel in clear (item FK).
     */
    val takesPartInNotes: Boolean
        get() = !revoked &&
            accountKind != ACCOUNT_KIND_GUEST &&
            features?.let { FEATURE_NOTES in it && FEATURE_SEALED in it } == true

    /** Whether this entry can carry the marks of the stream channels (STREAM-MARKS-SYNC rule 30). */
    val takesPartInStreamMarks: Boolean
        get() = !revoked &&
            accountKind != ACCOUNT_KIND_GUEST &&
            features?.let { FEATURE_STREAM_MARKS in it && FEATURE_SEALED in it } == true

    /**
     * Whether remote commands may arrive through this entry (DEVICE-EXCHANGE 1.18 item GC): never a `guest` account,
     * and only a server that lists `command` together with `sealed`, since a command never travels in clear.
     */
    val acceptsCommands: Boolean
        get() = !revoked && accountKind != ACCOUNT_KIND_GUEST && carriesCommands(features)

    /**
     * Whether remote schedule requests may use this entry (DEVICE-EXCHANGE 1.15 item FQ): never a `guest`
     * account, and only a server that lists `schedule` together with `sealed`.
     */
    val takesPartInSchedule: Boolean
        get() = !revoked && accountKind != ACCOUNT_KIND_GUEST && carriesSchedule(features)

    /** Whether the server keeps a settings standard (1.12 item EO): the actions are shown only when it says so. */
    val offersSettings: Boolean
        get() = features?.contains(FEATURE_SETTINGS) == true

    /**
     * Whether the sealed ticket channel may use this entry (DEVICE-EXCHANGE 1.20 item GI): never a `guest`
     * account, and only a server that lists both `tickets` and `sealed`, since packets never travel in clear.
     */
    val takesPartInTickets: Boolean
        get() = !revoked &&
            accountKind != ACCOUNT_KIND_GUEST &&
            features?.let { FEATURE_TICKETS in it && FEATURE_SEALED in it } == true

    /**
     * Whether the sealed file-delivery channel may use this entry (DEVICE-EXCHANGE 1.36 item HT): never a `guest`
     * account, and only a server that lists both `files` and `sealed`, since transfers never travel in clear.
     */
    val takesPartInFiles: Boolean
        get() = !revoked &&
            accountKind != ACCOUNT_KIND_GUEST &&
            features?.let { FEATURE_FILES in it && FEATURE_SEALED in it } == true

    /**
     * Whether a standard of this entry is sealed (1.28 items GY and HA): the server lists `settings`, `settings-sealed`
     * and `sealed` together. Without all three the standard stays `formatVersion` 1.
     */
    val offersSealedSettings: Boolean
        get() = features?.containsAll(listOf(FEATURE_SETTINGS, FEATURE_SETTINGS_SEALED, FEATURE_SEALED)) == true

    /**
     * Server-side `circle-v1` negotiation state (DEVICE-EXCHANGE 1.43 section 67, P22): requires a `member`
     * account and both `circle` and `sealed` in `welcome.features`. When a member server answered without
     * either feature, surfaces [CircleServerSupport.SERVER_NEEDS_UPDATE] silently without weakening security.
     */
    val circleServerSupport: CircleServerSupport
        get() = when {
            revoked -> CircleServerSupport.UNKNOWN
            accountKind == ACCOUNT_KIND_GUEST -> CircleServerSupport.GUEST_NOT_PERMITTED
            features == null -> CircleServerSupport.UNKNOWN
            carriesCircle(features) -> CircleServerSupport.SUPPORTED
            else -> CircleServerSupport.SERVER_NEEDS_UPDATE
        }

    /** True only when this member entry's server advertises both `circle` and `sealed` (1.43 section 67.1). */
    val takesPartInCircle: Boolean
        get() = circleServerSupport == CircleServerSupport.SUPPORTED

    /** P22: member server answered `welcome` without `circle` and `sealed`; caller surfaces quiet update notice. */
    val circleServerNeedsUpdate: Boolean
        get() = circleServerSupport == CircleServerSupport.SERVER_NEEDS_UPDATE

    /** The server address as `host:port`, with IPv6 hosts in brackets so the port stays readable. */
    fun serverAddress(): String = if (':' in host) "[$host]:$port" else "$host:$port"

    /** Distinguishes two accounts on the same server by naming the login alongside the server address. */
    fun serverLabel(): String {
        val hostPort = serverAddress()
        val trimmedLogin = login.trim()
        return if (trimmedLogin.isNotEmpty()) "$trimmedLogin - $hostPort" else hostPort
    }

    /**
     * True when this server is offline and has not answered for days, or has no recorded answer timestamp yet
     * while another server is currently online.
     */
    fun isStaleServerAt(
        nowMs: Long,
        isOffline: Boolean,
        hasAnotherOnlineServer: Boolean = false,
    ): Boolean = isOffline && when (val answered = lastAnsweredAtMs) {
        null -> hasAnotherOnlineServer
        else -> (nowMs - answered) >= STALE_SERVER_AGE_MS
    }

    /**
     * Human-readable account or server name for novice-facing status lines: prefers [login], falls back to a
     * non-IP [host], and returns null when neither is a friendly name (raw IP literal or blank).
     */
    fun friendlyDisplayName(): String? =
        login.trim().takeIf { it.isNotEmpty() && !isIpLiteral(it) }
            ?: host.trim().takeIf { it.isNotEmpty() && !isIpLiteral(it) }

    // DIAGNOSTIC-REPORT section 10: host, login and pin are private; the generated form would print all three.
    override fun toString(): String =
        "DeviceExchangeAccountEntry(host=$REDACTED, port=$port, login=$REDACTED, deviceId=$deviceId, " +
            "pinnedCertificate=${pinnedCertificate?.let { REDACTED }}, autoAttach=$autoAttach, " +
            "publicEndpoint=${publicEndpoint?.let { REDACTED }}, outgoing=$outgoing, pinCapable=$pinCapable, " +
            "features=$features, accountKind=$accountKind, pinnedKey=${pinnedKey?.let { REDACTED }}, " +
            "syncNotes=$syncNotes, revoked=$revoked)"

    companion object {
        const val FEATURE_CLIPBOARD = "clipboard"
        const val FEATURE_SEALED = "sealed"
        const val FEATURE_NOTES = "notes"
        const val FEATURE_STREAM_MARKS = "stream-marks"
        const val FEATURE_TICKETS = "tickets"
        const val FEATURE_FILES = "files"
        const val FEATURE_FILE_RESUME = "file-resume"
        const val FEATURE_SETTINGS = "settings"
        const val FEATURE_SETTINGS_SEALED = "settings-sealed"
        const val FEATURE_COMMAND = "command"
        const val FEATURE_SCHEDULE = "schedule"
        const val FEATURE_CIRCLE = "circle"
        const val ACCOUNT_KIND_MEMBER = "member"
        const val ACCOUNT_KIND_GUEST = "guest"
        const val STALE_SERVER_DAYS = 3L
        private const val HOURS_PER_DAY = 24L
        private const val MINUTES_PER_HOUR = 60L
        private const val SECONDS_PER_MINUTE = 60L
        private const val MILLIS_PER_SECOND = 1_000L
        const val STALE_SERVER_AGE_MS =
            STALE_SERVER_DAYS * HOURS_PER_DAY * MINUTES_PER_HOUR * SECONDS_PER_MINUTE * MILLIS_PER_SECOND

        private val LOGIN = Regex("[A-Za-z0-9._-]{3,64}")

        /** A stream may carry command frames only when its `welcome` lists `command` and `sealed` (item GC). */
        fun carriesCommands(features: Collection<String>?): Boolean =
            features?.let { FEATURE_COMMAND in it && FEATURE_SEALED in it } == true

        /** A stream may carry schedule frames only when its `welcome` lists `schedule` and `sealed` (1.15 item FQ). */
        fun carriesSchedule(features: Collection<String>?): Boolean =
            features?.let { FEATURE_SCHEDULE in it && FEATURE_SEALED in it } == true

        /** A stream may carry `circle-*` frames only when `welcome` lists `circle` and `sealed` (1.43 section 67.1). */
        fun carriesCircle(features: Collection<String>?): Boolean =
            features?.let { FEATURE_CIRCLE in it && FEATURE_SEALED in it } == true

        /** The login form of 5.1: 3 to 64 characters of `[a-z0-9._-]`, compared case-insensitively. */
        fun isValidLogin(login: String?): Boolean = login != null && LOGIN.matches(login)

        /** True when [value] is a literal IPv4 or IPv6 address (with or without brackets or port). */
        internal fun isIpLiteral(value: String): Boolean {
            val trimmed = value.trim()
            return trimmed.isNotEmpty() && (
                ExchangeCheckLadder.familyOf(trimmed) != null ||
                    ExchangeEndpoint.parse(trimmed)?.let { ExchangeCheckLadder.familyOf(it.host) != null } == true
                )
        }
    }
}

/** What proves the account at enrollment (5.2, 5.3); neither value is ever stored or logged. */
sealed interface DeviceExchangeCredential {

    class Password(val value: String) : DeviceExchangeCredential {
        init {
            PrivateDiagnosticValues.register(value)
        }

        override fun toString(): String = "Password(***)"
    }

    class PairingCode(val value: String) : DeviceExchangeCredential {
        init {
            PrivateDiagnosticValues.register(value)
        }

        override fun toString(): String = "PairingCode(***)"
    }
}

/**
 * What lets `register` create an account (19 items AP and AQ): exactly one of a one-time invitation from an
 * invitation string or the deployment's shared invitation password. Neither is ever stored or logged.
 */
sealed interface DeviceExchangeInvitation {

    class OneTime(val value: String) : DeviceExchangeInvitation {
        init {
            PrivateDiagnosticValues.register(value)
        }

        override fun toString(): String = "OneTime(***)"
    }

    class SharedPassword(val value: String) : DeviceExchangeInvitation {
        init {
            PrivateDiagnosticValues.register(value)
        }

        override fun toString(): String = "SharedPassword(***)"
    }
}

/** How this device describes itself in `enroll` (7.2); `receiver` is the 6.1 object, present with that role. */
data class DeviceExchangeEnrollment(
    val deviceName: String,
    val productVersion: String,
    val roles: List<String>,
    val receiver: JsonObject? = null,
    /** Declared at `enroll` only (17 item AG); the server keeps it with the device record. */
    val capabilities: List<String> = listOf(CAPABILITY_PIN_V1),
    /** Optional `circle-v1` membership proof declared on re-enrollment (1.43 section 67.1). */
    val circle: DeviceExchangeCircleRecord? = null,
    /** True when the user explicitly supplied [deviceName] on a form; false preserves stored names on re-enroll. */
    val explicitDeviceName: Boolean = false,
) {

    companion object {
        /** The capability to attach a protected resource: ask for the PIN, present it, take a refusal. */
        const val CAPABILITY_PIN_V1 = "pin-v1"
        const val ROLE_RESOURCE_PRODUCER = "resource-producer"
        const val ROLE_RESOURCE_CONSUMER = "resource-consumer"
        const val ROLE_BROADCASTER = "broadcaster"
        const val ROLE_RECEIVER = "receiver"

        /** Sends and receives clipboard values (22 item BV); tells the account's other devices who takes part. */
        const val ROLE_CLIPBOARD = "clipboard"

        /** Syncs the account's notes (item FI); only devices holding it are a note box's recipients. */
        const val ROLE_NOTES = "notes"

        /** Syncs the pinned and favourite channels (STREAM-MARKS-SYNC rule 30). */
        const val ROLE_STREAM_MARKS = "stream-marks"

        /** Receives sealed ticket packets on this account (1.20 item GI); recognized in directory only. */
        const val ROLE_TICKET_INBOX = "ticket-inbox"

        /** Receives sealed file deliveries on this account (1.36 item HT). */
        const val ROLE_FILE_INBOX = "file-inbox"

        /**
         * Every role this product may take on an entry, declared at `enroll` ahead of use (item AC), so making the
         * entry the outgoing one later needs no second enrollment and no password.
         */
        fun declaredRoles(
            producer: Boolean,
            broadcaster: Boolean,
            receiver: Boolean = false,
            clipboard: Boolean = false,
            notes: Boolean = false,
            fileInbox: Boolean = false,
            streamMarks: Boolean = false,
        ): List<String> =
            listOfNotNull(
                ROLE_RESOURCE_CONSUMER,
                ROLE_RESOURCE_PRODUCER.takeIf { producer },
                ROLE_BROADCASTER.takeIf { broadcaster },
                ROLE_RECEIVER.takeIf { receiver },
                ROLE_CLIPBOARD.takeIf { clipboard },
                ROLE_NOTES.takeIf { notes },
                ROLE_FILE_INBOX.takeIf { fileInbox },
                ROLE_STREAM_MARKS.takeIf { streamMarks },
            )
    }
}

/** The members of `welcome`, which `enrolled` carries as well (7.2). */
data class DeviceExchangeWelcome(
    val account: String?,
    val publicEndpoint: String?,
    val keepaliveSeconds: Int?,
    val features: List<String>,
    val serverVersion: String?,
    /** `member` or `guest` (19 item AO); a server that sends none is a 0.20 server, read as `member`. */
    val accountKind: String? = null,
    /** Optional server limit in sealed bytes for `ticket-put` (1.20 item GI), null when omitted. */
    val ticketBytes: Long? = null,
    /** Optional server limit in sealed bytes for one `file-put` (1.36 item HT), null when omitted. */
    val fileBytes: Long? = null,
    /** Optional server limit of unacknowledged transfers per account (1.36 item HT), null when omitted. */
    val filesPerAccount: Int? = null,
    /** Optional server limit in total stored sealed bytes per account (1.36 item HT), null when omitted. */
    val fileBytesPerAccount: Long? = null,
    /** Optional server limit of pending `circle-box` records per account (1.43 section 67.3), null when omitted. */
    val circleBoxesPerAccount: Int? = null,
    /** Optional server limit of stored `circle-box` bytes per account (1.43 section 67.3), null when omitted. */
    val circleBytesPerAccount: Long? = null,
) {

    // The account is the login and the endpoint an address the sink must know (DIAGNOSTIC-REPORT section 10).
    init {
        PrivateDiagnosticValues.register(account, publicEndpoint)
    }

    override fun toString(): String =
        "DeviceExchangeWelcome(account=${account?.let { REDACTED }}, " +
            "publicEndpoint=${publicEndpoint?.let { REDACTED }}, keepaliveSeconds=$keepaliveSeconds, " +
            "features=$features, serverVersion=$serverVersion, accountKind=$accountKind)"
}

/** How an enrollment ended; only [Enrolled] stored a token. */
sealed interface DeviceExchangeEnrollResult {

    /**
     * [leafFingerprint] and [keyFingerprint] name the certificate the enrolling stream accepted, which a pinned
     * entry keeps as its pin (19 item AY); null where no TLS connector stood behind the answer.
     */
    data class Enrolled(
        val welcome: DeviceExchangeWelcome,
        val leafFingerprint: String? = null,
        val keyFingerprint: String? = null,
    ) : DeviceExchangeEnrollResult {
        override fun toString(): String =
            "Enrolled(welcome=$welcome, leafFingerprint=${leafFingerprint?.let { REDACTED }}, " +
                "keyFingerprint=${keyFingerprint?.let { REDACTED }})"
    }

    /** [reason] is a 7.10 reason, or [REASON_TOKEN_NOT_STORED] when the secret store refused the token. */
    data class Refused(val reason: String) : DeviceExchangeEnrollResult

    /** The user has to see and accept [presented] before the entry may pin it (amendment D). */
    data class CertificateUntrusted(val presented: String) : DeviceExchangeEnrollResult {
        override fun toString(): String = "CertificateUntrusted(presented=$REDACTED)"
    }

    data class CertificateChanged(val pinned: String, val presented: String) : DeviceExchangeEnrollResult {
        override fun toString(): String = "CertificateChanged(pinned=$REDACTED, presented=$REDACTED)"
    }

    /**
     * A connection string named [expected] on a first contact with no held pin, and the server presented
     * [presented] instead (contract DEVICE-EXCHANGE 5.5 "Trust"): refused with both fingerprints shown and no
     * option to pin.
     */
    data class CertificateNotNamed(val expected: String, val presented: String) : DeviceExchangeEnrollResult {
        override fun toString(): String = "CertificateNotNamed(expected=$REDACTED, presented=$REDACTED)"
    }

    data class Unreachable(val cause: IOException) : DeviceExchangeEnrollResult

    /**
     * The handshake completed and the `enroll` was written, but the stream closed or answered nothing the
     * contract names (18 item AN). A server that refuses a member out of bounds drops the stream like this, so
     * it is not an unreachable host and the user must not be told it is.
     */
    data class NoAnswer(val cause: IOException) : DeviceExchangeEnrollResult

    companion object {
        const val REASON_TOKEN_NOT_STORED = "token-not-stored"
    }
}

/**
 * A one-time pairing code of 5.3 - single use, valid for minutes - that another device enrolls with instead of
 * the password. [expiresAt] is the server's text, carried on unread. Neither member is ever stored or logged.
 */
class DeviceExchangePairingCode(val code: String, val expiresAt: String?) {
    init {
        PrivateDiagnosticValues.register(code)
    }

    override fun toString(): String = "DeviceExchangePairingCode(code=$REDACTED, expiresAt=$expiresAt)"
}

/** How an in-place address edit ended (contract DEVICE-EXCHANGE item AA). */
sealed interface DeviceExchangeAddressChange {

    data class Changed(val entry: DeviceExchangeAccountEntry) : DeviceExchangeAddressChange

    /** Another entry already holds the new address with this login; one device holds one entry per identity. */
    data object IdentityTaken : DeviceExchangeAddressChange

    /** The secret store refused the token under the new identity; nothing was changed. */
    data object TokenNotMoved : DeviceExchangeAddressChange
}

/** Negotiation verdict for `circle-v1` support on a server entry (DEVICE-EXCHANGE 1.43, P22). */
enum class CircleServerSupport {
    SUPPORTED,
    SERVER_NEEDS_UPDATE,
    GUEST_NOT_PERMITTED,
    UNKNOWN,
}

/** How removing an entry ended (item AB); both forget the token and the entry and keep every resource. */
enum class DeviceExchangeRemoval {
    REVOKED,

    /** The server was not reached: the old device stays in the account's list until another device revokes it. */
    FORGOTTEN_LOCALLY,
}
