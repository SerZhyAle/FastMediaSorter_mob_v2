package com.sza.fastmediasorter.domain.remotecontrol.verbs

import android.content.Context
import com.google.gson.JsonObject
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.screencapture.RemoteScreenshotPerformer
import com.sza.fastmediasorter.core.screencapture.RemoteScreenshotResult
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandAnswer
import com.sza.fastmediasorter.domain.remotecontrol.RemoteConfirm
import com.sza.fastmediasorter.domain.remotecontrol.RemoteRiskClass
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbExit
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbHandler
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbSpec
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import javax.inject.Inject

/**
 * `device screenshot`: captures this device's screen once through the OS's own projection
 * consent (REMOTE-CONTROL rule 26). `reads-user-data`, so a controller needs that grant; the
 * system dialog itself is answered by a person at this device, and a refusal or an unanswered
 * dialog is a failed capture, not a decline (ADR-2). Absent where the build has no capture
 * engine: the performer set resolves empty and rule 20's omission engages.
 */
class DeviceScreenshotRemoteVerb @Inject constructor(
    private val performers: Set<@JvmSuppressWildcards RemoteScreenshotPerformer>,
) : RemoteVerbHandler {
    override val spec: RemoteVerbSpec = SPEC

    override fun available(): Boolean = performers.isNotEmpty()

    override fun describe(context: Context, args: JsonObject): String =
        context.getString(R.string.remote_command_verb_device_screenshot)

    override suspend fun run(args: JsonObject): RemoteCommandAnswer {
        val performer = performers.firstOrNull() ?: return failed()
        val flow = performer.requestCapture()
        val result = withTimeoutOrNull(spec.timeoutMs.toLong()) {
            flow.first { it is RemoteScreenshotResult.Saved || it is RemoteScreenshotResult.Failed }
        }
        performer.reset()
        Timber.d("S5242: remote device screenshot result=$result")
        return if (result is RemoteScreenshotResult.Saved) {
            RemoteCommandAnswer.done(
                JsonObject().apply { addProperty(KEY_PATH, result.file.absolutePath) },
            )
        } else {
            failed()
        }
    }

    private fun failed() = RemoteCommandAnswer(
        RemoteCommandAnswer.STATUS_FAILED,
        RemoteCommandAnswer.EXIT_FAILED,
        message = "The screenshot was not taken.",
    )

    companion object {
        private const val KEY_PATH = "path"

        // The system consent dialog is answered by a person at the device; rule 26 states no
        // bound of its own, so the rule 10 person-answer bound is the wait's ceiling.
        private const val REQUEST_TIMEOUT_MS = 60_000

        val SPEC = RemoteVerbSpec(
            name = "device screenshot",
            summary = "Capture this device's screen once; the system asks the person at it for permission.",
            riskClass = RemoteRiskClass.READS_USER_DATA,
            confirm = RemoteConfirm.GRANT,
            timeoutMs = REQUEST_TIMEOUT_MS,
            exitCodes = listOf(
                RemoteVerbExit(RemoteCommandAnswer.EXIT_OK, "done"),
                RemoteVerbExit(RemoteCommandAnswer.EXIT_FAILED, "the screenshot was not taken"),
            ),
        )
    }
}
