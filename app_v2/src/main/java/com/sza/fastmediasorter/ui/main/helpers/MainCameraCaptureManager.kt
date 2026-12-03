package com.sza.fastmediasorter.ui.main.helpers

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.result.ActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.fragment.app.FragmentActivity
import com.google.android.material.snackbar.Snackbar
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.save.SaveFallbackNotifier
import com.sza.fastmediasorter.data.capture.SaveResult
import com.sza.fastmediasorter.domain.usecase.CaptureSaveFallback
import com.sza.fastmediasorter.domain.usecase.CapturedMediaSave
import com.sza.fastmediasorter.ui.browse.managers.BrowseCameraCaptureManager
import com.sza.fastmediasorter.ui.cameracapture.CameraCaptureContract
import com.sza.fastmediasorter.ui.cameracapture.model.CameraCaptureMode
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * S0523 / S0563: the main-screen overflow "Camera" entry. It launches the in-app CameraX host
 * ([CameraCaptureActivity], which owns the CAMERA and RECORD_AUDIO permissions) in switchable mode
 * when both photo and video are available, so the user picks the mode in-screen; the host owns the
 * output file and returns the actually-captured media kind and path. The result persists through
 * [com.sza.fastmediasorter.domain.usecase.SaveCapturedMediaUseCase]: the destination the user chose
 * for that capture kind, else the phone's camera folder.
 */
class MainCameraCaptureManager(
    private val activity: FragmentActivity,
    private val coroutineScope: CoroutineScope,
    // S1195: an operation rather than the use case, so the host Activity routes it through its ViewModel.
    private val saveCapturedMedia: suspend (captured: File, isVideo: Boolean) -> CapturedMediaSave,
    // Owned by the host Activity (registered before STARTED); the host's result callback delegates here.
    private val launcher: ActivityResultLauncher<Intent>,
    private val ioDispatcher: CoroutineDispatcher,
) {

    // Scratch dir + extension-less base name handed to the host; the captured file is dir/base.<ext>.
    private var pendingDir: File? = null
    private var pendingBaseName: String? = null

    // S0566/ADR-2: the general entry launches a stay-open multi-capture session, so the host saves each
    // capture itself. This flag makes "do not move on result" explicit instead of inferring it from the
    // host's RESULT_CANCELED close; persisted across process death so a restored session stays authoritative.
    private var multiCapture = false

    /**
     * Launches the unified camera. [photoAvailable] / [videoAvailable] reflect the user settings AND
     * media capability already resolved by the caller. The in-screen PHOTO|VIDEO switch is offered only
     * when both are available; otherwise the host opens fixed in the single available mode.
     */
    fun captureCamera(photoAvailable: Boolean, videoAvailable: Boolean) {
        if (!activity.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)) {
            showSnackbar(R.string.camera_capture_error_no_camera_app)
            return
        }
        val videoOk = videoAvailable && BrowseCameraCaptureManager.hasVideoCaptureHandler(activity)
        if (!photoAvailable && !videoOk) {
            showSnackbar(R.string.camera_capture_error_no_camera_app)
            return
        }
        // S1579: creating the scratch dir touches the disk, so it no longer runs inline on the main
        // thread; the launch below resumes on the caller's main dispatcher to dispatch the intent.
        coroutineScope.launch {
            val dir = withContext(ioDispatcher) { createScratchDir() }
            if (dir == null) {
                showSnackbar(R.string.camera_capture_error_temp_file)
                return@launch
            }
            val baseName = "CAP_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val initialMode = if (photoAvailable) CameraCaptureMode.PHOTO else CameraCaptureMode.VIDEO
            val allowSwitch = photoAvailable && videoOk
            pendingDir = dir
            pendingBaseName = baseName
            multiCapture = true
            dispatch(
                CameraCaptureContract.createSwitchableIntent(
                    activity,
                    dir.absolutePath,
                    baseName,
                    initialMode,
                    allowSwitch,
                    multiCapture = true,
                ),
            )
        }
    }

    private fun dispatch(intent: Intent) {
        try {
            launcher.launch(intent)
        } catch (e: ActivityNotFoundException) {
            Timber.e(e, "quick camera: no handler for capture intent")
            showSnackbar(R.string.camera_capture_error_no_camera_app)
            clearPending()
        } catch (e: SecurityException) {
            Timber.e(e, "quick camera: launch denied")
            showSnackbar(R.string.camera_capture_error_permission_denied)
            clearPending()
        } catch (t: Throwable) {
            Timber.e(t, "quick camera: launch failed")
            showSnackbar(R.string.camera_capture_error_save_generic)
            clearPending()
        }
    }

    fun handleResult(result: ActivityResult) {
        if (multiCapture) {
            // S0566/ADR-2: the host already saved every in-session capture to its destination; the
            // manager must not move anything. Just drop the scratch bookkeeping for this session.
            clearPending()
            return
        }
        val dir = pendingDir
        val base = pendingBaseName
        if (dir == null || base == null) {
            showSnackbar(R.string.camera_capture_error_session_expired)
            return
        }
        if (result.resultCode != Activity.RESULT_OK) {
            clearPending()
            return
        }
        val mediaKind = CameraCaptureContract.readResultMediaKind(result.data)
        val isVideo = mediaKind == CameraCaptureMode.VIDEO
        val captured = CameraCaptureContract.readResultOutputPath(result.data)?.let { File(it) }
            ?: File(dir, base + if (isVideo) ".mp4" else ".jpg")
        val name = captured.name
        // S3927: this callback runs on the main thread and the existence probe is disk I/O, so it
        // runs off-Main here. It also catches a scratch dir the OS reclaimed across process death,
        // which restoreState no longer checks.
        coroutineScope.launch {
            if (!withContext(ioDispatcher) { captured.exists() }) {
                Timber.w("quick camera: captured file missing path=%s", captured.path)
                withContext(Dispatchers.Main) {
                    clearPending()
                    showSnackbar(R.string.camera_capture_error_session_expired)
                }
                return@launch
            }
            val saved = saveCapturedMedia(captured, isVideo)
            pendingDir = null
            pendingBaseName = null
            withContext(Dispatchers.Main) {
                when (saved.result) {
                    is SaveResult.Success -> showSnackbar(savedMessage(name, saved.fallback))
                    SaveResult.Failure.Io -> showSnackbar(R.string.camera_capture_error_io)
                    SaveResult.Failure.Generic -> showSnackbar(R.string.camera_capture_error_save_generic)
                }
            }
        }
    }

    private fun savedMessage(name: String, fallback: CaptureSaveFallback?): String =
        fallback?.let { SaveFallbackNotifier.fallbackText(activity, it.folderLabel, it.unavailableName) }
            ?: activity.getString(R.string.camera_capture_saved, name)

    /** App-private scratch dir; the host writes here and the saver moves the result to its destination. */
    private fun createScratchDir(): File? = try {
        val base = activity.getExternalFilesDir(null) ?: activity.filesDir
        File(base, "Capture").takeIf { it.exists() || it.mkdirs() }
    } catch (e: Exception) {
        Timber.e(e, "quick camera: scratch dir creation failed")
        null
    }

    private fun clearPending() {
        val dir = pendingDir
        val base = pendingBaseName
        // S1593: the bookkeeping is dropped synchronously so the paths are snapshotted before any new
        // session can start, but the two deletions are disk writes and every caller is on the main
        // thread (result callback / launch catch blocks). NonCancellable because coroutineScope is the
        // host Activity's lifecycleScope: without it a destroy right after the result would drop the
        // deletion and leak scratch files, a guarantee the previous inline delete did give.
        pendingDir = null
        pendingBaseName = null
        multiCapture = false
        if (dir == null || base == null) return
        coroutineScope.launch(ioDispatcher + NonCancellable) {
            File(dir, "$base.jpg").delete()
            File(dir, "$base.mp4").delete()
        }
    }

    /**
     * S0564: persist the pending quick-capture target before the host Activity may be killed (process
     * death while the in-app camera host is foreground). Mirrors [BrowseCameraCaptureManager.saveState]
     * but simpler - the destination is resolved at save time, so no resource id is persisted. Without this
     * the in-memory fields are lost and [handleResult] abandons the captured file with session_expired.
     */
    fun saveState(outState: Bundle) {
        pendingDir?.absolutePath?.let { outState.putString(KEY_PENDING_DIR, it) }
        pendingBaseName?.let { outState.putString(KEY_PENDING_BASE, it) }
        outState.putBoolean(KEY_PENDING_MULTI, multiCapture)
    }

    /**
     * S0564: restore the pending quick-capture target after process death so [handleResult] can
     * complete the save instead of returning session_expired. The scratch dir is app-private
     * ([createScratchDir]) and normally survives the kill; if the OS reclaimed it, [handleResult]'s
     * off-Main existence probe finds no captured file and takes the session_expired path. S3927: the
     * dir is not probed here because the host calls this from onCreate on the main thread.
     */
    fun restoreState(savedState: Bundle) {
        val dirPath = savedState.getString(KEY_PENDING_DIR) ?: return
        val base = savedState.getString(KEY_PENDING_BASE) ?: return
        pendingDir = File(dirPath)
        pendingBaseName = base
        multiCapture = savedState.getBoolean(KEY_PENDING_MULTI, false)
    }

    private fun showSnackbar(msgRes: Int) {
        Snackbar.make(activity.window.decorView.rootView, msgRes, Snackbar.LENGTH_LONG).show()
    }

    private fun showSnackbar(message: String) {
        Snackbar.make(activity.window.decorView.rootView, message, Snackbar.LENGTH_LONG).show()
    }

    private companion object {
        const val KEY_PENDING_DIR = "main_cam_pending_dir"
        const val KEY_PENDING_BASE = "main_cam_pending_base"
        const val KEY_PENDING_MULTI = "main_cam_pending_multi"
    }
}
