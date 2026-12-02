package com.sza.fastmediasorter.ui.cameracapture.helpers

import android.view.View
import androidx.annotation.StringRes
import androidx.camera.video.VideoRecordEvent
import com.google.android.material.snackbar.Snackbar
import com.sza.fastmediasorter.R
import timber.log.Timber
import java.io.File
import java.util.concurrent.Executors

/**
 * S4995: maps CameraX [VideoRecordEvent.Finalize] error codes to user-facing messages, moves
 * failed-recording file inspection/deletion off the main thread, and builds the in-window error
 * Snackbar shared by capture error branches.
 */
internal object CameraRecordingFinalizePolicy {

    @StringRes
    fun errorMessageRes(error: Int): Int = when (error) {
        VideoRecordEvent.Finalize.ERROR_NO_VALID_DATA -> R.string.camera_capture_error_video_no_data
        VideoRecordEvent.Finalize.ERROR_INSUFFICIENT_STORAGE -> R.string.camera_capture_error_video_storage
        else -> R.string.camera_capture_error_video_failed
    }

    fun showAnchoredErrorSnackbar(
        root: View,
        modeSelector: View,
        actionBar: View,
        @StringRes messageRes: Int,
        persistent: Boolean,
    ): Snackbar {
        val anchor = if (modeSelector.visibility == View.VISIBLE) modeSelector else actionBar
        val duration = if (persistent) Snackbar.LENGTH_INDEFINITE else Snackbar.LENGTH_LONG
        return Snackbar.make(root, messageRes, duration).apply {
            setAnchorView(anchor)
            if (persistent) setAction(R.string.ok) { dismiss() }
            show()
        }
    }

    /**
     * Only deletes outputs that hold nothing playable; CameraX documents size, duration, and
     * storage-limit errors as still yielding usable truncated files when non-empty.
     */
    fun shouldDeleteOutputFile(error: Int, fileExists: Boolean, fileLength: Long): Boolean =
        error == VideoRecordEvent.Finalize.ERROR_NO_VALID_DATA || !fileExists || fileLength == 0L

    fun logAndCleanupErrorAsync(outputFile: File, error: Int) {
        val noValidData = error == VideoRecordEvent.Finalize.ERROR_NO_VALID_DATA ||
            error == VideoRecordEvent.Finalize.ERROR_SOURCE_INACTIVE
        if (noValidData) {
            Timber.w("CameraCaptureSessionManager: recording ended with no valid data ($error)")
        } else {
            Timber.e("CameraCaptureSessionManager: recording finalize error $error")
        }
        val executor = Executors.newSingleThreadExecutor()
        executor.execute {
            runCatching {
                val exists = outputFile.exists()
                val length = if (exists) outputFile.length() else 0L
                if (exists && shouldDeleteOutputFile(error, exists, length) && !outputFile.delete()) {
                    Timber.w("CameraCaptureSessionManager: could not delete unusable recording ${outputFile.name}")
                }
            }.onFailure {
                Timber.w(it, "CameraCaptureSessionManager: finalize cleanup failed for ${outputFile.name}")
            }
        }
        executor.shutdown()
    }
}
