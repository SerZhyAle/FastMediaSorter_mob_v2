package com.sza.fastmediasorter.domain.remotecontrol

import com.google.gson.JsonObject
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTransport

/** Risk classes of APP-COMMANDS rule 13; [wire] is the manifest token. */
enum class RemoteRiskClass(val wire: String) {
    SAFE("safe"),
    READS_USER_DATA("reads-user-data"),
    WRITES_USER_DATA("writes-user-data"),
    LEAVES_MACHINE("leaves-machine"),
    DEVICE_POWER("device-power"),
    RUNS_CODE("runs-code"),
    ;

    companion object {
        fun fromWire(value: String?): RemoteRiskClass? = entries.firstOrNull { it.wire == value }
    }
}

enum class RemoteConsentMode(val wire: String) {
    ASK("ask"),
    ALWAYS("always"),
    ;

    companion object {
        /** An unreadable or missing mode reads as the stricter one (REMOTE-CONTROL rule 10). */
        fun fromWire(value: String?): RemoteConsentMode = entries.firstOrNull { it.wire == value } ?: ASK
    }
}

/** Per-command access level stored per controller (REMOTE-CONTROL 0.19 rules 9 and 10). */
enum class RemoteAccessLevel(val wire: String) {
    NO_ACCESS("no-access"),
    ASK("ask"),
    ALWAYS("always"),
    ;

    fun toConsentMode(): RemoteConsentMode? = when (this) {
        NO_ACCESS -> null
        ASK -> RemoteConsentMode.ASK
        ALWAYS -> RemoteConsentMode.ALWAYS
    }

    companion object {
        /** Unreadable or missing level fails closed to no access (REMOTE-CONTROL rule 9). */
        fun fromWire(value: String?): RemoteAccessLevel =
            entries.firstOrNull { it.wire == value } ?: NO_ACCESS

        fun fromConsentMode(mode: RemoteConsentMode?): RemoteAccessLevel = when (mode) {
            null -> NO_ACCESS
            RemoteConsentMode.ASK -> ASK
            RemoteConsentMode.ALWAYS -> ALWAYS
        }
    }
}

/** Identifies one controller inside one carrier scope (REMOTE-CONTROL 0.18 rule 9). */
data class RemoteControllerKey(
    val deviceId: String,
    val transport: RemoteTransport = RemoteTransport.SERVER,
) {
    /** Backward-compatible token for `offered_devices_v1`: bare id on server, prefixed on Drive. */
    fun offerToken(): String = if (transport == RemoteTransport.SERVER) deviceId else "${transport.wire}:$deviceId"
}

/** Pending per-command level updates for one controller device in one carrier scope. */
data class RemoteControllerVerbUpdate(
    val deviceId: String,
    val deviceName: String,
    val changes: Map<String, RemoteAccessLevel>,
    val transport: RemoteTransport = RemoteTransport.SERVER,
) {
    val key: RemoteControllerKey get() = RemoteControllerKey(deviceId, transport)
}

/** Pending per-command updates for one carrier's local new-device default template (REMOTE-CONTROL 0.26 rule 9). */
data class RemoteNewDeviceTemplateUpdate(
    val transport: RemoteTransport,
    val changes: Map<String, RemoteAccessLevel>,
)

/** A trusted controller carrying `e2e-v1` and a pinned `e2eKey` inside one carrier scope. */
data class RemoteTrustedController(
    val deviceId: String,
    val deviceName: String,
    val e2eKey: String,
    val transport: RemoteTransport,
) {
    val key: RemoteControllerKey get() = RemoteControllerKey(deviceId, transport)
}

/** `remote.confirm` of a manifest verb: `device` asks on the target whatever the class mode says. */
enum class RemoteConfirm(val wire: String) {
    GRANT("grant"),
    DEVICE("device"),
}

/** A request read only from an opened box; the controller id is the box's verified sender. */
data class RemoteCommandRequest(
    val requestId: String,
    val fromDeviceId: String,
    val verb: String,
    val args: JsonObject,
    val issuedAtMillis: Long,
    val ttlSeconds: Int,
    val transport: RemoteTransport = RemoteTransport.SERVER,
    /** The asker's program name from this device's own directory record, never from the request (rule 4). */
    val senderProduct: String? = null,
    /** True when the target device runs in REMOTE-CONTROL 0.29 `personal` access mode. */
    val personalMode: Boolean = false,
    /** True only when the box sender holds a verified current-epoch `circle-v1` tag for this scope (P9). */
    val circleVerified: Boolean = false,
    /** True when the box sender is revoked, key-changed, or carries an unverified `circle-v1` record. */
    val circleRejected: Boolean = false,
) {
    val controllerKey: RemoteControllerKey get() = RemoteControllerKey(fromDeviceId, transport)
}

/** An answer in the shape of REMOTE-CONTROL section 2.2; statuses and exits follow APP-COMMANDS rules 11 and 12. */
data class RemoteCommandAnswer(
    val status: String,
    val exit: Int,
    val reason: String? = null,
    val message: String = "",
    val data: JsonObject? = null,
) {
    val isRefusal: Boolean get() = status != STATUS_DONE && status != STATUS_ACCEPTED

    companion object {
        const val STATUS_DONE = "done"
        const val STATUS_ACCEPTED = "accepted"
        const val STATUS_REFUSED = "refused"
        const val STATUS_BUSY = "busy"
        const val STATUS_FAILED = "failed"

        const val EXIT_OK = 0
        const val EXIT_FAILED = 1
        const val EXIT_NOT_PROVEN = 2
        const val EXIT_USAGE = 10
        const val EXIT_NOT_READY = 11
        const val EXIT_PERMISSION = 12
        const val EXIT_STOPPED = 16

        const val REASON_NOT_PERMITTED = "not-permitted"
        const val REASON_DECLINED = "declined"
        const val REASON_EXPIRED = "expired"
        const val REASON_UNKNOWN_VERB = "unknown-verb"
        const val REASON_BAD_ARGUMENT = "bad-argument"
        const val REASON_BUSY = "busy"
        const val REASON_TARGET_MISSING = "target-missing"
        const val REASON_SCHEMA = "schema"

        fun done(data: JsonObject? = null) = RemoteCommandAnswer(STATUS_DONE, EXIT_OK, data = data)

        fun notPermitted() = refused(EXIT_PERMISSION, REASON_NOT_PERMITTED, "The target does not permit this request.")

        fun declined() = refused(EXIT_STOPPED, REASON_DECLINED, "The person on the target declined the request.")

        fun expired() = refused(EXIT_NOT_PROVEN, REASON_EXPIRED, "The request is outside its time window.")

        fun unknownVerb() = refused(EXIT_USAGE, REASON_UNKNOWN_VERB, "The verb is not a remote verb of this product.")

        fun badArgument() = refused(EXIT_USAGE, REASON_BAD_ARGUMENT, "An argument is unknown or of the wrong kind.")

        /** A payload `v` above the one this target reads (REMOTE-CONTROL section 3, APP-COMMANDS rule 12). */
        fun schema() = refused(EXIT_NOT_PROVEN, REASON_SCHEMA, "The request is of a newer schema than the target.")

        fun busy() = RemoteCommandAnswer(STATUS_BUSY, EXIT_NOT_READY, REASON_BUSY, "The target is busy.")

        fun targetMissing() =
            RemoteCommandAnswer(STATUS_FAILED, EXIT_NOT_READY, REASON_TARGET_MISSING, "The named thing does not exist.")

        private fun refused(exit: Int, reason: String, message: String) =
            RemoteCommandAnswer(STATUS_REFUSED, exit, reason, message)
    }
}

/**
 * What one controller may ask. Grants are stored and judged per command in [verbs]; [classes] holds the
 * lowest-level class summary for backward-compatible older builds and legacy v1 decoding
 * (REMOTE-CONTROL 0.19 rules 9 and 10).
 */
data class RemoteControllerGrant(
    val deviceId: String,
    val deviceName: String,
    val classes: Map<RemoteRiskClass, RemoteConsentMode> = mapOf(RemoteRiskClass.SAFE to RemoteConsentMode.ALWAYS),
    val verbs: Map<String, RemoteAccessLevel> = emptyMap(),
    val transport: RemoteTransport = RemoteTransport.SERVER,
    /** Ephemeral in-memory marker for a verified `personal` circle member (never persisted to `grants_v3`). */
    val personalCircleMember: Boolean = false,
) {
    val key: RemoteControllerKey get() = RemoteControllerKey(deviceId, transport)

    fun levelFor(spec: RemoteVerbSpec, allSpecs: Collection<RemoteVerbSpec>): RemoteAccessLevel =
        RemoteCommandGrantTable.effectiveLevel(this, spec, allSpecs)

    fun isAllowed(allSpecs: Collection<RemoteVerbSpec>): Boolean =
        allSpecs.any { levelFor(it, allSpecs) != RemoteAccessLevel.NO_ACCESS }

    companion object {
        /** Default mode when a class is granted later: only `safe` defaults to `always`. */
        fun defaultMode(riskClass: RemoteRiskClass): RemoteConsentMode =
            if (riskClass == RemoteRiskClass.SAFE) RemoteConsentMode.ALWAYS else RemoteConsentMode.ASK

        fun defaultFor(
            deviceId: String,
            deviceName: String,
            allSpecs: Collection<RemoteVerbSpec>,
            transport: RemoteTransport = RemoteTransport.SERVER,
        ): RemoteControllerGrant {
            val defaultVerbs = RemoteCommandGrantTable.defaultVerbsFor(allSpecs)
            return RemoteControllerGrant(
                deviceId = deviceId,
                deviceName = deviceName,
                classes = RemoteCommandGrantTable.legacyClassSummary(defaultVerbs, allSpecs),
                verbs = defaultVerbs,
                transport = transport,
            )
        }
    }
}

/** One line of the on-device command log; arguments are never stored (CLI-EVENT-STREAM redaction). */
data class RemoteCommandLogEntry(
    val timeMillis: Long,
    val controllerName: String?,
    val deviceId: String,
    val verified: Boolean,
    val verb: String?,
    val riskClass: RemoteRiskClass?,
    val status: String,
    val reason: String?,
) {
    companion object {
        const val STATUS_SEALED_FAILED = "sealed-failed"
        const val REASON_PROMPT_NOT_SHOWN = "prompt-not-shown"
        const val VERB_NEW_DEVICE_INHERITED = "new-devices"
        const val REASON_INHERITED_SAFE = "new-device-inherited-safe"
        const val REASON_INHERITED_ALL = "new-device-inherited-all"
        const val REASON_INHERITED_CUSTOM = "new-device-inherited-custom"
        const val REASON_LOCAL_ONLY_REFUSED = "local-only-refused"
    }
}
