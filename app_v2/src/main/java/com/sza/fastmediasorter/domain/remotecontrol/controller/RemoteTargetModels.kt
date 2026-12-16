package com.sza.fastmediasorter.domain.remotecontrol.controller

import com.google.gson.JsonObject
import com.sza.fastmediasorter.domain.remotecontrol.RemoteAccessLevel
import com.sza.fastmediasorter.domain.remotecontrol.RemoteRiskClass

/** One option of a target's remote verb (APP-COMMANDS rule 18 `args[]`); [kind] is the manifest token. */
data class RemoteTargetArg(
    val name: String,
    val kind: String,
    val required: Boolean,
    val default: String?,
    val values: List<String>,
    val description: String,
    val title: String? = null,
) {
    companion object {
        const val KIND_BOOL = "bool"
        const val KIND_ENUM = "enum"
        const val KIND_INT = "int"
    }
}

/** One remote verb as the target's own `commands` answer lists it; [risk] is the manifest token as written. */
data class RemoteTargetVerb(
    val name: String,
    val summary: String,
    val risk: String,
    val args: List<RemoteTargetArg>,
    val timeoutMs: Long,
    val returns: String? = null,
    val remoteTitle: String? = null,
    val access: RemoteAccessLevel? = null,
) {
    val riskClass: RemoteRiskClass? get() = RemoteRiskClass.fromWire(risk)

    /**
     * REMOTE-CONTROL 0.13 rule 14: a verb that changes data, sends it off the target, controls its power or screen,
     * or runs terminal text on it is confirmed on the controller first (`writes-user-data`, `leaves-machine`,
     * `device-power`, `runs-code`), in addition to whatever the target asks or counts down. A class this build does
     * not know is confirmed too.
     */
    val needsConfirm: Boolean
        get() = when (riskClass) {
            RemoteRiskClass.SAFE, RemoteRiskClass.READS_USER_DATA -> false
            RemoteRiskClass.WRITES_USER_DATA,
            RemoteRiskClass.LEAVES_MACHINE,
            RemoteRiskClass.DEVICE_POWER,
            RemoteRiskClass.RUNS_CODE,
            null -> true
        }

    companion object {
        const val RETURNS_AFTER_SIGN_IN = "after-sign-in"
    }
}

/** Parsed target `commands` manifest with its version and whether `commands --lang` is supported. */
data class RemoteTargetManifest(
    val cliVersion: String? = null,
    val verbs: List<RemoteTargetVerb> = emptyList(),
) {
    val supportsLang: Boolean
        get() = verbs.firstOrNull { it.name == VERB_COMMANDS }
            ?.args?.any { it.name == ARG_LANG } == true

    private companion object {
        const val VERB_COMMANDS = "commands"
        const val ARG_LANG = "lang"
    }
}

/**
 * The carrier that reaches a target (WINDOW.md C1, REMOTE-CONTROL rule 25): the exchange server when both hold
 * one, else Google Drive when both hold the Drive channel. A Drive answer waits on polling, never instant (rule 24).
 */
enum class RemoteTransport(val wire: String) {
    SERVER("server"),
    VIA_GD("drive"),
    ;

    companion object {
        fun fromWire(value: String?): RemoteTransport? = entries.firstOrNull { it.wire == value }
    }
}

/** How one sent command ended, as the controller saw it (REMOTE-CONTROL rule 13). */
sealed interface RemoteSendOutcome {

    /** The target's own answer, opened from its box (rule 5). */
    data class Answered(
        val status: String,
        val exit: Int,
        val reason: String?,
        val data: JsonObject?,
        val truncated: Boolean,
    ) : RemoteSendOutcome

    /** The server could not deliver the request and said why in clear (DEVICE-EXCHANGE item GC). */
    data class ServerRefused(val reason: String) : RemoteSendOutcome

    data object TimedOut : RemoteSendOutcome

    /** Nothing left this phone: no live stream, no trusted key of the target, or a request above the bound. */
    data object NotSent : RemoteSendOutcome

    /** An answer came whose box did not open for this request (item DR). */
    data object SealedFailed : RemoteSendOutcome
}
