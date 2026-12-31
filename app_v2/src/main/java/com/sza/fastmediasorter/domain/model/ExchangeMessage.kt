package com.sza.fastmediasorter.domain.model

/**
 * One row of the shared table of connection messages (contract DEVICE-EXCHANGE 25 item CZ): the code the row is
 * known by in the table and in the log, where it comes from, and the step of the check ladder that says what to
 * try. A row whose [step] is null carries its own advice. The words live in string resources keyed by the row.
 *
 * [kind] is [Kind.PRODUCT] for a word of this program that is not a table row.
 */
enum class ExchangeMessage(val code: String, val kind: Kind, val step: ExchangeCheckStep?) {
    BAD_CREDENTIALS("bad-credentials", Kind.WIRE, ExchangeCheckStep.CREDENTIALS),
    BAD_CREDENTIALS_ONE_TIME_CODE("bad-credentials", Kind.WIRE, ExchangeCheckStep.CREDENTIALS),

    /** The answer to `admin-auth` itself (1.12 item EU): it carries a password and no login. */
    BAD_CREDENTIALS_ADMIN("bad-credentials", Kind.WIRE, null),
    DEVICE_REVOKED("device-revoked", Kind.WIRE, ExchangeCheckStep.DEVICE_REMOVED),
    SIGNED_OUT("signed-out", Kind.WIRE, ExchangeCheckStep.CREDENTIALS),
    VERSION_UNSUPPORTED("version-unsupported", Kind.WIRE, ExchangeCheckStep.OPERATOR),
    TLS_REQUIRED("tls-required", Kind.WIRE, ExchangeCheckStep.OPERATOR),
    ID_COLLISION("id-collision", Kind.WIRE, null),
    CAPACITY("capacity", Kind.WIRE, ExchangeCheckStep.OPERATOR),
    PORT_UNAVAILABLE("port-unavailable", Kind.WIRE, ExchangeCheckStep.OPERATOR),

    /** A `refused.reason` and also a reason of a `cast-result`; the table row is the same. */
    UNAVAILABLE("unavailable", Kind.WIRE, ExchangeCheckStep.PC_ASLEEP),
    RATE_LIMITED("rate-limited", Kind.WIRE, ExchangeCheckStep.SIGN_IN_RATE),
    PROTECTION_UNSUPPORTED("protection-unsupported", Kind.WIRE, null),
    INVITATION_INVALID("invitation-invalid", Kind.WIRE, ExchangeCheckStep.INVITATION),
    LOGIN_TAKEN("login-taken", Kind.WIRE, null),
    PASSWORD_POLICY("password-policy", Kind.WIRE, null),
    LIMIT_REACHED("limit-reached", Kind.WIRE, ExchangeCheckStep.OPERATOR),
    LIMIT_REACHED_CLIPBOARD("limit-reached", Kind.WIRE, null),
    NOT_PERMITTED("not-permitted", Kind.WIRE, null),
    DECLINED("declined", Kind.CAST, null),
    TIMEOUT("timeout", Kind.CAST, null),
    UNSUPPORTED("unsupported", Kind.CAST, null),
    UNREACHABLE_SERVER("unreachable", Kind.LOCAL, ExchangeCheckStep.PC_ASLEEP),
    UNREACHABLE_DEVICE("unreachable", Kind.LOCAL, ExchangeCheckStep.PC_ASLEEP),
    UNANSWERED("unanswered", Kind.LOCAL, ExchangeCheckStep.OPERATOR),
    TLS_FAILED("tls-failed", Kind.LOCAL, ExchangeCheckStep.DEVICE_CLOCK),
    CERTIFICATE_CHANGED("certificate-changed", Kind.LOCAL, ExchangeCheckStep.CERTIFICATE),

    /** 1.34 item HQ: a first-contact connection string's `fp` does not match the server's leaf. */
    CERTIFICATE_NOT_NAMED("certificate-not-named", Kind.LOCAL, ExchangeCheckStep.INVITATION),
    EMPTY_CREDENTIAL("empty-credential", Kind.LOCAL, null),
    SERVER_OFFLINE("server-offline", Kind.STATE, ExchangeCheckStep.PC_ASLEEP),
    SESSION_REPLACED("session-replaced", Kind.STATE, null),
    RESOURCE_LOCKED("resource-locked", Kind.STATE, null),
    CLIPBOARD_EMPTY("clipboard-empty", Kind.RESULT, null),

    /** The four rows of 27 item DR: why sealed content does not go somewhere, or did not open here. */
    E2E_MISSING("e2e-missing", Kind.STATE, null),
    KEY_CHANGED("key-changed", Kind.STATE, null),
    SERVER_NO_E2E("server-no-e2e", Kind.STATE, ExchangeCheckStep.OPERATOR),
    SEALED_FAILED("sealed-failed", Kind.LOCAL, null),

    /** 1.12 item FB: this device holds a key, the producer of the content has none. */
    E2E_MISSING_PEER("e2e-missing-peer", Kind.STATE, null),

    /**
     * A connection string or broadcast descriptor of a higher major than this program reads (amendment 2026-10-17,
     * shared with LIVE-BROADCAST). The text is fixed by the contract and never asks the user to update.
     */
    FORMAT_UNSUPPORTED("format-unsupported", Kind.LOCAL, null),

    /** An unknown `refused.reason` (7.10): the generic refusal, sent to whoever runs the server. */
    REFUSED("refused", Kind.WIRE, ExchangeCheckStep.OPERATOR),

    /** 1.12 item EU: the sign-in of an administration stream reached a server whose remote administration is off. */
    ADMIN_DISABLED("admin-disabled", Kind.WIRE, null),

    /** 1.12 item EV: an administration session lapsed - either ending, and never the wrong-password row. */
    ADMIN_SESSION_ENDED("admin-session-ended", Kind.STATE, null),

    /**
     * The four refusals of the settings standard (1.12 item EP), reached through [ofSettings] only: notes sync and
     * the administration replies send the same reason strings with other meanings.
     */
    SETTINGS_NOT_FOUND("not-found", Kind.WIRE, null),
    SETTINGS_INVALID_PAYLOAD("invalid-payload", Kind.WIRE, null),
    SETTINGS_APP_ID_MISMATCH("app-id-mismatch", Kind.WIRE, ExchangeCheckStep.OPERATOR),
    SETTINGS_VERSION_INCOMPATIBLE("version-incompatible", Kind.WIRE, ExchangeCheckStep.OPERATOR),

    /** 1.28 item HB: this device was added after the sealed standard was saved, so no box is addressed to it. */
    SETTINGS_NOT_ADDRESSED("settings-not-addressed", Kind.LOCAL, null),

    /** 1.18 item GE: why a command to another device did not run, reached through [ofCommand] only. */
    COMMAND_UNAVAILABLE("unavailable", Kind.COMMAND, ExchangeCheckStep.PC_ASLEEP),
    COMMAND_UNSUPPORTED("unsupported", Kind.COMMAND, null),
    COMMAND_NOT_PERMITTED("not-permitted", Kind.COMMAND, null),
    COMMAND_DECLINED("declined", Kind.COMMAND, null),
    COMMAND_EXPIRED("expired", Kind.COMMAND, null),
    COMMAND_TIMEOUT("timeout", Kind.COMMAND, null),

    /** 1.15 item FU: why a remote-schedule request did not apply, reached through [ofSchedule] only. */
    SCHEDULE_UNAVAILABLE("unavailable", Kind.SCHEDULE, ExchangeCheckStep.PC_ASLEEP),
    SCHEDULE_NOT_PERMITTED("not-permitted", Kind.SCHEDULE, null),
    SCHEDULE_UNSUPPORTED("unsupported", Kind.SCHEDULE, null),
    SCHEDULE_DECLINED("declined", Kind.SCHEDULE, null),
    SCHEDULE_INVALID_PAYLOAD("invalid-payload", Kind.SCHEDULE, null),
    SCHEDULE_NOT_FOUND("not-found", Kind.SCHEDULE, null),
    SCHEDULE_PIN_REQUIRED("pin-required", Kind.SCHEDULE, null),
    SCHEDULE_TIMEOUT("timeout", Kind.SCHEDULE, null),

    /** 1.36 item HY: why a file transfer did not start or could not be stored, reached through [ofFile] only. */
    NO_RECEIVER_FILE("no-receiver", Kind.FILE, null),
    LIMIT_REACHED_FILE("limit-reached", Kind.FILE, null),
    CAPACITY_FILE("capacity", Kind.FILE, null),

    /** 1.34 item HQ: the account directory lists no other device yet. */
    NO_OTHER_DEVICE("no-other-device", Kind.STATE, null),

    /** This device's secret store refused the token it was given; not a table row. */
    TOKEN_NOT_STORED("token-not-stored", Kind.PRODUCT, null);

    /**
     * Where the row comes from: a wire refusal, a cast result, a command result, a local class, a state or a plain
     * result. [BINDING] is a row a binding document of the contract adds to item CZ (`WEB-BINDING.md`), not the
     * README table.
     */
    enum class Kind { WIRE, CAST, COMMAND, SCHEDULE, FILE, LOCAL, STATE, RESULT, PRODUCT, BINDING }

    /** A failure with no reason of its own on the wire is walked along the ladder (item CY), not shown at once. */
    val walked: Boolean get() = code in WALKED_CODES

    companion object {
        const val REASON_NOT_ENROLLED = "not-enrolled"
        const val REASON_TOKEN_NOT_STORED = "token-not-stored"
        private const val REASON_BAD_CREDENTIALS = "bad-credentials"
        private const val REASON_LIMIT_REACHED = "limit-reached"

        private val WALKED_CODES = setOf("unreachable", "unanswered", "tls-failed")
        private val REFUSAL_KINDS = setOf(Kind.WIRE, Kind.BINDING)
        private val SETTINGS_ROWS = setOf(
            SETTINGS_NOT_FOUND,
            SETTINGS_INVALID_PAYLOAD,
            SETTINGS_APP_ID_MISMATCH,
            SETTINGS_VERSION_INCOMPATIBLE,
        )
        private val FILE_ROWS = setOf(
            NO_RECEIVER_FILE,
            LIMIT_REACHED_FILE,
            CAPACITY_FILE,
        )

        /**
         * The row for a `refused.reason`. [oneTimeCode] picks the "login or one-time code" text of
         * `bad-credentials`, [adminSignIn] its administration text, [clipboardSend] the clipboard text of
         * `limit-reached`. An unknown reason is [REFUSED]; `not-enrolled` (the entry holds no token) reads as a
         * removed device.
         */
        fun ofWire(
            reason: String,
            oneTimeCode: Boolean = false,
            clipboardSend: Boolean = false,
            adminSignIn: Boolean = false,
        ): ExchangeMessage = when (reason) {
            REASON_NOT_ENROLLED -> DEVICE_REVOKED
            REASON_TOKEN_NOT_STORED -> TOKEN_NOT_STORED
            REASON_BAD_CREDENTIALS -> badCredentials(oneTimeCode, adminSignIn)
            REASON_LIMIT_REACHED -> if (clipboardSend) LIMIT_REACHED_CLIPBOARD else LIMIT_REACHED
            else -> entries.firstOrNull {
                it.kind in REFUSAL_KINDS && it.code == reason && it !in SETTINGS_ROWS && it !in FILE_ROWS
            } ?: REFUSED
        }

        /** The row for a refusal of a file transfer frame (1.36 item HY); any other reason reads as [ofWire]. */
        fun ofFile(reason: String): ExchangeMessage =
            FILE_ROWS.firstOrNull { it.code == reason } ?: ofWire(reason)

        /** The row for a reason of a command request (1.18 item GE); any other reason is the generic refusal. */
        fun ofCommand(reason: String?): ExchangeMessage =
            entries.firstOrNull { it.kind == Kind.COMMAND && it.code == reason } ?: REFUSED

        /**
         * The row for a reason of a `schedule-result` (1.15 item FU). A clear `not-permitted` from the server
         * belongs to a guest account and maps to [NOT_PERMITTED]; a sealed one maps to [SCHEDULE_NOT_PERMITTED].
         * Any unknown reason is the generic refusal.
         */
        fun ofSchedule(reason: String?, clearServerRefusal: Boolean = false): ExchangeMessage = when {
            clearServerRefusal && reason == NOT_PERMITTED.code -> NOT_PERMITTED
            else -> entries.firstOrNull { it.kind == Kind.SCHEDULE && it.code == reason } ?: REFUSED
        }

        /** The row for a refusal of a settings frame (1.12 item EP); any other reason reads as [ofWire] reads it. */
        fun ofSettings(reason: String): ExchangeMessage =
            SETTINGS_ROWS.firstOrNull { it.code == reason } ?: ofWire(reason)

        private fun badCredentials(oneTimeCode: Boolean, adminSignIn: Boolean): ExchangeMessage = when {
            adminSignIn -> BAD_CREDENTIALS_ADMIN
            oneTimeCode -> BAD_CREDENTIALS_ONE_TIME_CODE
            else -> BAD_CREDENTIALS
        }

        /** The row for a reason of a `cast-result` (14.5 item R); anything else is the generic refusal. */
        fun ofCast(reason: String?): ExchangeMessage = when (reason) {
            UNAVAILABLE.code -> UNAVAILABLE
            DECLINED.code -> DECLINED
            TIMEOUT.code -> TIMEOUT
            UNSUPPORTED.code -> UNSUPPORTED
            else -> REFUSED
        }
    }
}
