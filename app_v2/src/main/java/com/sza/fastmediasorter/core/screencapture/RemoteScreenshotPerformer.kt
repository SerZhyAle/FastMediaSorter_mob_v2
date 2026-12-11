package com.sza.fastmediasorter.core.screencapture

import kotlinx.coroutines.flow.StateFlow
import java.io.File

/** Outcome of one remote single-frame capture (REMOTE-CONTROL rule 26). */
sealed interface RemoteScreenshotResult {
    data object Idle : RemoteScreenshotResult
    data object Capturing : RemoteScreenshotResult
    data class Saved(val file: File) : RemoteScreenshotResult
    data class Failed(val message: String) : RemoteScreenshotResult
}

/**
 * Starts the OS-consent single-frame capture for the remote `device screenshot` verb
 * (REMOTE-CONTROL rule 26): the system projection dialog is a person-at-the-device step no
 * controller can answer for the target. Bound as an empty multibinding by default, so flavors
 * without the capture engine resolve an empty set and the verb reports itself unavailable
 * (rule 20) - the same shape as [MenuScreenshotLauncher].
 */
interface RemoteScreenshotPerformer {

    /**
     * Starts the capture and returns the hot flow of its outcome. The flow reaches `Saved` or
     * `Failed` once per request; the person at the device may also never answer the system dialog,
     * which the caller bounds with its own wait.
     */
    fun requestCapture(): StateFlow<RemoteScreenshotResult>

    /** Returns the flow to `Idle` after the request was answered. */
    fun reset()
}
