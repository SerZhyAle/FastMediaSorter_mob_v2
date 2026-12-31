package com.sza.fastmediasorter.domain.remotecontrol.verbs

import android.content.Context
import com.google.gson.JsonObject
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.remotecontrol.DeviceQuestionArguments
import com.sza.fastmediasorter.domain.remotecontrol.DeviceQuestionManager
import com.sza.fastmediasorter.domain.remotecontrol.RemoteAccessCheck
import com.sza.fastmediasorter.domain.remotecontrol.RemoteAdmission
import com.sza.fastmediasorter.domain.remotecontrol.RemoteArgKind
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandAnswer
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandRequest
import com.sza.fastmediasorter.domain.remotecontrol.RemoteConfirm
import com.sza.fastmediasorter.domain.remotecontrol.RemoteControllerGrant
import com.sza.fastmediasorter.domain.remotecontrol.RemoteRiskClass
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbArg
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbExit
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbHandler
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbManifest
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbReturn
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbSpec
import javax.inject.Inject

/**
 * `device ask` of REMOTE-CONTROL rule 30: a short multiple-choice question in a notification; the tapped button is
 * the answer. Offered only while notifications can be seen (rule 20).
 */
class DeviceAskRemoteVerb @Inject constructor(
    private val questions: DeviceQuestionManager,
) : RemoteVerbHandler {
    override val spec: RemoteVerbSpec = SPEC

    override fun available(): Boolean = questions.canShow()

    override fun describe(context: Context, args: JsonObject): String =
        context.getString(R.string.remote_command_verb_device_ask)

    // Never reached: the decider takes the admit() path for every verb that answers it.
    override suspend fun run(args: JsonObject): RemoteCommandAnswer = RemoteCommandAnswer.badArgument()

    override suspend fun admit(
        request: RemoteCommandRequest,
        grant: RemoteControllerGrant,
        access: RemoteAccessCheck,
    ): RemoteAdmission {
        val parsed = DeviceQuestionArguments.parse(request.args)
        return if (parsed == null) {
            RemoteAdmission.Now(RemoteCommandAnswer.badArgument())
        } else {
            questions.admit(request, grant, parsed, access)
        }
    }

    companion object {
        const val NAME = "device ask"
        private const val MAX_WAIT_MS = 3_600_000

        val SPEC = RemoteVerbSpec(
            name = NAME,
            summary = "Show a short multiple-choice question on this phone and answer with the option the person taps.",
            riskClass = RemoteRiskClass.SAFE,
            confirm = RemoteConfirm.GRANT,
            args = listOf(
                RemoteVerbArg(
                    DeviceQuestionArguments.ARG_QUESTION_ID,
                    RemoteArgKind.STRING,
                    "Controller-chosen id of 1 to 64 characters from A-Z, a-z, 0-9, _ and -.",
                    required = true,
                ),
                RemoteVerbArg(
                    DeviceQuestionArguments.ARG_QUESTION,
                    RemoteArgKind.STRING,
                    "Plain-text question of 1 to 200 characters.",
                    required = true,
                ),
                RemoteVerbArg(
                    DeviceQuestionArguments.ARG_OPTIONS,
                    RemoteArgKind.ARRAY,
                    "Two to four distinct answer choices.",
                    required = true,
                    items = RemoteArgKind.STRING,
                ),
                RemoteVerbArg(
                    DeviceQuestionArguments.ARG_TIMEOUT_SECONDS,
                    RemoteArgKind.INT,
                    "Seconds to wait for a tap, 10 to 3600; 300 when omitted.",
                ),
            ),
            returns = listOf(
                RemoteVerbReturn("questionId", RemoteArgKind.STRING, "the question-id of the request"),
                RemoteVerbReturn("outcome", RemoteArgKind.STRING, "answered, no-reply or withdrawn"),
                RemoteVerbReturn("answer", RemoteArgKind.STRING, "the exact text of the tapped option"),
                RemoteVerbReturn("index", RemoteArgKind.INT, "zero-based position of the tapped option"),
                RemoteVerbReturn("answeredAt", RemoteArgKind.STRING, "RFC 3339 UTC time of the tap"),
            ),
            timeoutMs = MAX_WAIT_MS,
            idempotent = false,
            exitCodes = listOf(
                RemoteVerbExit(RemoteCommandAnswer.EXIT_OK, "answered"),
                RemoteVerbExit(RemoteCommandAnswer.EXIT_NOT_PROVEN, "no-reply"),
                RemoteVerbExit(RemoteCommandAnswer.EXIT_NOT_READY, "busy"),
                RemoteVerbExit(RemoteCommandAnswer.EXIT_PERMISSION, "not-permitted"),
                RemoteVerbExit(RemoteCommandAnswer.EXIT_STOPPED, "ask-withdrawn"),
            ),
            since = RemoteVerbManifest.CLI_VERSION,
        )
    }
}

/** `device ask-cancel` of rule 30: withdraws only a question the same controller asked; admitted out of band. */
class DeviceAskCancelRemoteVerb @Inject constructor(
    private val questions: DeviceQuestionManager,
) : RemoteVerbHandler {
    override val spec: RemoteVerbSpec = SPEC

    override fun describe(context: Context, args: JsonObject): String =
        context.getString(R.string.remote_command_verb_device_ask_cancel)

    // Withdrawal needs the asking controller, which only the grant overload carries.
    override suspend fun run(args: JsonObject): RemoteCommandAnswer = cancelled(false)

    override suspend fun run(args: JsonObject, grant: RemoteControllerGrant): RemoteCommandAnswer {
        val questionId = DeviceQuestionArguments.questionId(args)
        return if (questionId == null) {
            RemoteCommandAnswer.badArgument()
        } else {
            cancelled(questions.withdraw(grant.key, questionId))
        }
    }

    private fun cancelled(value: Boolean) =
        RemoteCommandAnswer.done(JsonObject().apply { addProperty(KEY_CANCELLED, value) })

    companion object {
        const val NAME = "device ask-cancel"
        const val KEY_CANCELLED = "cancelled"

        val SPEC = RemoteVerbSpec(
            name = NAME,
            summary = "Withdraw a question this controller asked on this phone.",
            riskClass = RemoteRiskClass.SAFE,
            confirm = RemoteConfirm.GRANT,
            args = listOf(
                RemoteVerbArg(
                    DeviceQuestionArguments.ARG_QUESTION_ID,
                    RemoteArgKind.STRING,
                    "The question-id of the question to withdraw.",
                    required = true,
                ),
            ),
            returns = listOf(
                RemoteVerbReturn(KEY_CANCELLED, RemoteArgKind.BOOL, "true when a waiting question was withdrawn"),
            ),
            since = RemoteVerbManifest.CLI_VERSION,
            outOfBand = true,
        )
    }
}
