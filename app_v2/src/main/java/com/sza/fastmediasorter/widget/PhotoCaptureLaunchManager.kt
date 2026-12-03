package com.sza.fastmediasorter.widget

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.os.bundleOf
import androidx.savedstate.SavedStateRegistryOwner
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.capability.MediaCapabilities
import com.sza.fastmediasorter.core.save.SaveFallbackNotifier
import com.sza.fastmediasorter.data.capture.SaveResult
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.usecase.CapturedMediaSave
import com.sza.fastmediasorter.domain.usecase.SaveCapturedMediaUseCase
import com.sza.fastmediasorter.ui.cameracapture.helpers.CameraLocationProvider
import com.sza.fastmediasorter.ui.cameracapture.helpers.HeadlessPhotoCapturer
import com.sza.fastmediasorter.ui.cameracapture.helpers.PhotoGeotagMiss
import com.sza.fastmediasorter.ui.cameracapture.helpers.showToast
import com.sza.fastmediasorter.ui.cameracapture.model.CameraAspectSelection
import com.sza.fastmediasorter.ui.player.standalone.PhotoVideoStandaloneActivity
import com.sza.fastmediasorter.util.CaptureFileNamer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File

/**
 * S0790-S0794 - all business logic for the edge-gesture "take photo" family, kept out of the thin
 * [PhotoCaptureLaunchActivity] trampoline (Rule 3).
 *
 * Flow: resolve photo availability -> CAMERA permission -> [HeadlessPhotoCapturer] takes a single
 * photo with no visible camera UI -> on success either save to the chosen photo destination and toast
 * (plain take-photo, [autoAction] null), or route the captured photo into [PhotoVideoStandaloneActivity]
 * with the given auto-action (send-to / draw editor / OCR-translate).
 *
 * The capture is headless (no [com.sza.fastmediasorter.ui.cameracapture.CameraCaptureActivity]): the
 * previous design opened that full screen in auto-capture mode and read the shot back via an activity
 * result, but the trampoline's `android:noHistory` teardown destroyed it while the camera was in the
 * foreground, so the result never came back and no photo was ever saved (S0790-S0794 device fail).
 *
 * @param autoAction one of [PhotoVideoStandaloneActivity.AUTO_ACTION_SEND_TO] /
 *   [PhotoVideoStandaloneActivity.AUTO_ACTION_DRAW], or null for a plain silent save.
 */
@Suppress("LongParameterList") // Host-supplied pieces plus the factory's injected dependencies.
class PhotoCaptureLaunchManager(
    private val activity: Activity,
    private val settingsRepository: SettingsRepository,
    private val mediaCapabilities: MediaCapabilities,
    private val saveCapturedMedia: SaveCapturedMediaUseCase,
    private val applicationScope: CoroutineScope,
    private val coroutineScope: CoroutineScope,
    private val autoAction: String?,
    private val capturer: HeadlessPhotoCapturer,
    private val locationProvider: CameraLocationProvider,
    private val requestPermission: () -> Unit,
    private val finish: () -> Unit,
) {

    private var pendingDir: File? = null
    private var pendingBaseName: String? = null

    // S0766: geotag is opt-in; resolved once from settings in start() and read on the capture path.
    private var geotagEnabled = false

    // S1478: the stored photo frame shape, resolved with the geotag flag and handed to the capture so
    // a headless shot ends up with the same proportions the camera screen would have produced.
    private var aspectSelection = CameraAspectSelection.DEFAULT

    // True between the CAMERA request and its answer. The dialog outlives a recreation of this
    // trampoline, so a restored host waits for that answer instead of allocating a second shot and
    // asking again on top of the dialog still showing.
    private var awaitingPermission = false
    private var settingsResolved = false

    // An answer delivered to a restored host before start() resolved the settings; replayed after.
    private var deferredPermissionResult: Boolean? = null

    init {
        (activity as? SavedStateRegistryOwner)?.savedStateRegistry?.let { registry ->
            if (registry.isRestored) restorePending(registry.consumeRestoredStateForKey(STATE_KEY))
            registry.registerSavedStateProvider(STATE_KEY) {
                bundleOf(
                    KEY_DIR to pendingDir?.absolutePath,
                    KEY_BASE_NAME to pendingBaseName,
                    KEY_AWAITING_PERMISSION to awaitingPermission,
                )
            }
        }
    }

    private fun restorePending(saved: Bundle?) {
        val dir = saved?.getString(KEY_DIR) ?: return
        val base = saved.getString(KEY_BASE_NAME) ?: return
        pendingDir = File(dir)
        pendingBaseName = base
        awaitingPermission = saved.getBoolean(KEY_AWAITING_PERMISSION)
    }

    /** Entry point from the trampoline's onCreate. */
    fun start() {
        coroutineScope.launch {
            val settings = settingsRepository.getSettings().first()
            val photoAvailable = !settings.disableCameraCapture && mediaCapabilities.supportsImages
            geotagEnabled = settings.cameraGeotagEnabled
            aspectSelection = CameraAspectSelection.fromStored(settings.cameraAspectRatio)
            withContext(Dispatchers.Main) {
                // S0766: warm the location source early (opt-in + permission held) so a cached fix is
                // ready by the shutter; a headless shot never blocks waiting for a fresh fix.
                locationProvider.startIfAllowed(activity, geotagEnabled)
                settingsResolved = true
                if (awaitingPermission) {
                    deferredPermissionResult?.let { granted ->
                        deferredPermissionResult = null
                        onPermissionResult(granted)
                    }
                } else {
                    prepareAndLaunch(photoAvailable)
                }
            }
        }
    }

    fun onPermissionResult(granted: Boolean) {
        if (!settingsResolved) {
            deferredPermissionResult = granted
            return
        }
        awaitingPermission = false
        if (granted) performCapture() else toastAndFinish(R.string.camera_permission_required)
    }

    private suspend fun prepareAndLaunch(photoAvailable: Boolean) {
        if (!activity.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY) || !photoAvailable) {
            toastAndFinish(R.string.camera_capture_error_no_camera_app)
            return
        }
        val dir = withContext(Dispatchers.IO) { createScratchDir() } ?: run {
            toastAndFinish(R.string.camera_capture_error_temp_file)
            return
        }
        pendingDir = dir
        val fileName = CaptureFileNamer.shared.allocate(CaptureFileNamer.CaptureKind.PHOTO, ".jpg")
        pendingBaseName = fileName.removeSuffix(".jpg")
        if (hasCameraPermission()) {
            performCapture()
        } else {
            awaitingPermission = true
            requestPermission()
        }
    }

    // S0790-S0794: headless single shot - no visible camera screen, no inter-activity result hop.
    private fun performCapture() {
        val dir = pendingDir
        val base = pendingBaseName
        if (dir == null || base == null) {
            toastAndFinish(R.string.camera_capture_error_temp_file)
            return
        }
        val captured = File(dir, "$base.jpg")
        capturer.capture(
            outputFile = captured,
            geotag = locationProvider.geotagFor(activity, geotagEnabled),
            selection = aspectSelection,
            onSaved = { geotagMiss -> onCaptured(captured, geotagMiss) },
            onError = { error ->
                Timber.e(error, "PhotoCaptureLaunchManager: headless capture failed")
                coroutineScope.launch {
                    clearPending()
                    toastAndFinish(R.string.camera_capture_error_save_generic)
                }
            },
        )
    }

    private fun onCaptured(captured: File, geotagMiss: PhotoGeotagMiss?) {
        coroutineScope.launch {
            if (!withContext(Dispatchers.IO) { captured.exists() }) {
                clearPending()
                toastAndFinish(R.string.camera_capture_error_session_expired)
                return@launch
            }
            geotagMiss?.showToast(activity)
            if (autoAction == null) saveAndToast(captured) else routeToViewer(captured)
        }
    }

    // S0790: plain take-photo - persist to the chosen photo destination and toast, no viewer.
    private fun saveAndToast(captured: File) {
        // The trampoline is noHistory and may be torn down while a network upload is still running, so
        // the save and its report live on the application scope and hold no member of this manager;
        // only finishing waits on the screen.
        val appContext = activity.applicationContext
        val saveChain = saveCapturedMedia
        val save = applicationScope.launch {
            val saved = saveChain(captured, isVideo = false)
            val message = resultMessage(appContext, saved, captured.name)
            withContext(Dispatchers.Main) { Toast.makeText(appContext, message, Toast.LENGTH_LONG).show() }
        }
        coroutineScope.launch {
            save.join()
            pendingDir = null
            pendingBaseName = null
            withContext(Dispatchers.Main) { finish() }
        }
    }

    // S0791/S0792/S0794: hand the captured photo to the standalone viewer with the requested auto-action
    // (send-to / draw editor / OCR-translate). The scratch file is kept (the viewer reads it) and cleaned
    // by the OS with the app-private Capture dir, so it is not deleted here.
    private suspend fun routeToViewer(captured: File) {
        val uri = try {
            withContext(Dispatchers.IO) {
                FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", captured)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Timber.e(t, "PhotoCaptureLaunchManager: FileProvider failed")
            toastAndFinish(R.string.camera_capture_error_save_generic)
            return
        }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, MIME_JPEG)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            setClass(activity, PhotoVideoStandaloneActivity::class.java)
            putExtra(PhotoVideoStandaloneActivity.EXTRA_AUTO_ACTION, autoAction)
        }
        runCatching { activity.startActivity(intent) }
            .onFailure { Timber.w(it, "PhotoCaptureLaunchManager: failed to open viewer") }
        pendingDir = null
        pendingBaseName = null
        finish()
    }

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(activity, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    private fun createScratchDir(): File? = try {
        val base = activity.getExternalFilesDir(null) ?: activity.filesDir
        File(base, "Capture").takeIf { it.exists() || it.mkdirs() }
    } catch (e: Exception) {
        Timber.e(e, "PhotoCaptureLaunchManager: scratch dir creation failed")
        null
    }

    private suspend fun clearPending() {
        val dir = pendingDir
        val base = pendingBaseName
        pendingDir = null
        pendingBaseName = null
        if (dir != null && base != null) withContext(Dispatchers.IO) { File(dir, "$base.jpg").delete() }
    }

    private fun toast(message: String) {
        Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
    }

    private fun toastAndFinish(msgRes: Int) {
        toast(activity.getString(msgRes))
        finish()
    }

    private companion object {
        private const val MIME_JPEG = "image/jpeg"
        private const val STATE_KEY = "photo_capture_launch_pending"
        private const val KEY_DIR = "dir"
        private const val KEY_BASE_NAME = "base_name"
        private const val KEY_AWAITING_PERMISSION = "awaiting_permission"

        private fun resultMessage(context: Context, saved: CapturedMediaSave, name: String): String =
            when (saved.result) {
                is SaveResult.Success ->
                    saved.fallback
                        ?.let { SaveFallbackNotifier.fallbackText(context, it.folderLabel, it.unavailableName) }
                        ?: context.getString(R.string.camera_capture_saved, name)
                SaveResult.Failure.Io -> context.getString(R.string.camera_capture_error_io)
                SaveResult.Failure.Generic -> context.getString(R.string.camera_capture_error_save_generic)
            }
    }
}
