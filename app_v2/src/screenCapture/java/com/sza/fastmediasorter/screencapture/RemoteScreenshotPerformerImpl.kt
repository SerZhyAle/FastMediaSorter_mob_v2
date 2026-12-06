package com.sza.fastmediasorter.screencapture

import android.content.Context
import android.content.Intent
import com.sza.fastmediasorter.core.screencapture.RemoteScreenshotPerformer
import com.sza.fastmediasorter.core.screencapture.RemoteScreenshotResult
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The capture engine's performer for the remote `device screenshot` verb: it opens the OS consent
 * activity and publishes what the capture flow completes (REMOTE-CONTROL rule 26). The activity
 * and the capture service are in this process and write back through [publish], so the answer
 * never crosses an IPC surface, while the system dialog stays a person-at-the-device step no
 * controller can answer (ADR-2).
 */
@Singleton
class RemoteScreenshotPerformerImpl @Inject constructor(
    @ApplicationContext private val context: Context,
) : RemoteScreenshotPerformer {

    private val state = MutableStateFlow<RemoteScreenshotResult>(RemoteScreenshotResult.Idle)

    override fun requestCapture(): StateFlow<RemoteScreenshotResult> {
        state.value = RemoteScreenshotResult.Capturing
        context.startActivity(
            Intent(context, ScreenCaptureConsentActivity::class.java).apply {
                // The performer is application-scope, never an Activity, so the consent screen
                // needs its own task.
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(ScreenCaptureConsentActivity.EXTRA_REMOTE_CAPTURE, true)
            },
        )
        return state.asStateFlow()
    }

    override fun reset() {
        state.value = RemoteScreenshotResult.Idle
    }

    /**
     * False once the verb has answered: a person who allows the system dialog after the verb's wait
     * ran out must not get a capture nobody is waiting for (rule 26 - no capture outlives its answer).
     */
    fun isAwaiting(): Boolean = state.value == RemoteScreenshotResult.Capturing

    /** The single writer the consent flow's own components use to complete a remote request. */
    fun publish(result: RemoteScreenshotResult) {
        state.value = result
    }
}
