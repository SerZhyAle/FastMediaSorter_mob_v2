package com.sza.fastmediasorter.domain.remotecontrol

import android.content.Context
import com.google.gson.JsonObject
import kotlinx.coroutines.Deferred

/** Argument kinds of a remote verb; `path` of APP-COMMANDS rule 18 is left out by REMOTE-CONTROL rule 6. */
enum class RemoteArgKind(val wire: String) {
    STRING("string"),
    INT("int"),
    BOOL("bool"),
    ENUM("enum"),

    /** REMOTE-CONTROL 0.25 rule 7: the remote-only array descriptor; its element kind is [RemoteVerbArg.items]. */
    ARRAY("array"),
}

data class RemoteVerbArg(
    val name: String,
    val kind: RemoteArgKind,
    val description: String,
    val required: Boolean = false,
    val values: List<String> = emptyList(),
    val title: String? = null,
    val items: RemoteArgKind? = null,
)

data class RemoteVerbReturn(val name: String, val kind: RemoteArgKind, val description: String)

data class RemoteVerbExit(val code: Int, val meaning: String)

/** One manifest entry in the shape of APP-COMMANDS rule 18, plus the `remote` member of REMOTE-CONTROL rule 7. */
data class RemoteVerbSpec(
    val name: String,
    val summary: String,
    val riskClass: RemoteRiskClass,
    val confirm: RemoteConfirm,
    val args: List<RemoteVerbArg> = emptyList(),
    val returns: List<RemoteVerbReturn> = emptyList(),
    val coldStart: String = COLD_START_REFUSE,
    val timeoutMs: Int = DEFAULT_TIMEOUT_MS,
    val idempotent: Boolean = true,
    val exitCodes: List<RemoteVerbExit> = listOf(RemoteVerbExit(RemoteCommandAnswer.EXIT_OK, "done")),
    val since: String = DEFAULT_SINCE,
    val title: String? = null,
    /** REMOTE-CONTROL rule 12: admitted without waiting for the serial turn when no consent prompt is needed. */
    val outOfBand: Boolean = false,
) {
    companion object {
        const val COLD_START_REFUSE = "refuse"
        const val COLD_START_ONESHOT = "oneshot"
        const val DEFAULT_TIMEOUT_MS = 5_000
        const val DEFAULT_SINCE = "1.0"
    }
}

/** What [RemoteVerbHandler.admit] decided: an answer now, or a wait the serial turn does not hold (rule 12). */
sealed interface RemoteAdmission {
    data class Now(val answer: RemoteCommandAnswer) : RemoteAdmission

    class Later(val outcome: Deferred<RemoteCommandAnswer>) : RemoteAdmission
}

/** Re-reads the switch, the grant and the pinned key of the controller behind an admitted request. */
fun interface RemoteAccessCheck {
    suspend fun permitted(): Boolean
}

/**
 * One remote verb. A new verb is a handler contributed into the injected set, with no change to the decider.
 * No handler takes a path, a file name, a shell command, a script or a secret (REMOTE-CONTROL rules 6 and 7),
 * and none changes the listening switch, the grants or the local APP-COMMANDS setting (case R12).
 */
interface RemoteVerbHandler {
    val spec: RemoteVerbSpec

    /**
     * REMOTE-CONTROL rule 20: false while the verb's platform permission has not been given. An unavailable
     * verb is absent from the remote `commands` and its request is answered `unknown-verb`, never refused
     * at runtime; a handler needing a permission injects the application context and checks it here.
     */
    fun available(): Boolean = true

    /** The request in the phone's own words for the consent prompt, arguments included (REMOTE-CONTROL rule 10). */
    fun describe(context: Context, args: JsonObject): String

    /**
     * Suspend variant of [describe] for handlers that look up local state before showing the
     * consent prompt.
     */
    suspend fun describeForPrompt(context: Context, args: JsonObject): String = describe(context, args)

    /** Runs with arguments the decider already checked against [RemoteVerbSpec.args]. */
    suspend fun run(args: JsonObject): RemoteCommandAnswer

    /** Runs with the verified controller grant when the handler needs per-controller context (e.g. `commands`). */
    suspend fun run(args: JsonObject, grant: RemoteControllerGrant): RemoteCommandAnswer = run(args)

    /**
     * REMOTE-CONTROL rule 12 pending slots: a verb that waits for a person answers here and is never [run];
     * null keeps the ordinary path. [access] re-judges the controller while the wait lasts.
     */
    suspend fun admit(
        request: RemoteCommandRequest,
        grant: RemoteControllerGrant,
        access: RemoteAccessCheck,
    ): RemoteAdmission? = null

    /** Work that must wait until [answer] is on the wire, such as ending the process for `quit`. */
    suspend fun afterAnswer(answer: RemoteCommandAnswer) = Unit
}
