package com.sza.fastmediasorter.widget

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Environment
import android.widget.EditText
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.save.SaveFallbackNotifier
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.capture.CameraCaptureSaver
import com.sza.fastmediasorter.data.capture.CameraCaptureTarget
import com.sza.fastmediasorter.data.capture.SaveResult
import com.sza.fastmediasorter.data.transfer.UnifiedFileOperationHandler
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.usecase.RefreshResourceFileCountsUseCase
import com.sza.fastmediasorter.ui.cameracapture.CameraCaptureActivity
import com.sza.fastmediasorter.ui.cameracapture.CameraCaptureContract
import com.sza.fastmediasorter.ui.cameracapture.model.CameraCaptureMode
import com.sza.fastmediasorter.util.CaptureDestinationPolicy
import com.sza.fastmediasorter.util.CaptureFileNamer
import com.sza.fastmediasorter.util.showBoundToHost
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File

/**
 * S0369 - all business logic for the quick camera-capture widget tap, kept out of the thin
 * [CameraQuickCaptureActivity] trampoline (Rule 3).
 *
 * Flow: load the per-widget target -> defensive availability gate (global camera disable, missing
 * or invalid target) -> CAMERA permission -> capture via [CameraCaptureActivity] -> save into the
 * bound target through the shared [CameraCaptureSaver]. Network/cloud targets reuse the app-wide
 * [UnifiedFileOperationHandler] copy backend (no parallel save subsystem). Post-capture naming
 * follows the existing app-level camera settings (`skipCameraFilenameDialog`).
 *
 * @param launchCapture invoked with the prepared capture intent; the trampoline owns the
 *   `ActivityResultLauncher` and routes the result back via [onCaptureResult].
 */
@Suppress("LongParameterList") // Host-supplied surface plus the factory's injected dependencies.
class CameraQuickCaptureLaunchManager(
    private val activity: Activity,
    private val appWidgetId: Int,
    private val settingsRepository: SettingsRepository,
    private val cameraCaptureSaver: CameraCaptureSaver,
    private val saveFallbackNotifier: SaveFallbackNotifier,
    private val fileOperationHandler: UnifiedFileOperationHandler,
    private val refreshResourceFileCounts: dagger.Lazy<RefreshResourceFileCountsUseCase>,
    private val coroutineScope: CoroutineScope,
    private val requestPermission: () -> Unit,
    private val launchCapture: (Intent) -> Unit,
    private val finish: () -> Unit,
) {

    private var pendingTempFile: File? = null
    private var target: CameraCaptureTarget? = null

    // S0371: per-widget capture mode resolved in start(); drives the launch intent + temp extension.
    private var isVideoMode: Boolean = false

    // S3803: the step the flow is parked in, persisted so a recreation after process death resumes it
    // instead of restarting it or discarding the capture the opaque camera host already wrote.
    private var stage: Stage = Stage.STARTING

    /** Entry point from the trampoline's onCreate on a fresh launch; a recreation calls [restoreState]. */
    fun start() {
        stage = Stage.STARTING
        coroutineScope.launch {
            val settings = settingsRepository.getSettings().first()
            isVideoMode = withContext(Dispatchers.IO) {
                CameraQuickCaptureWidgetProvider.captureMode(activity, appWidgetId) ==
                    CameraQuickCaptureWidgetProvider.CAPTURE_MODE_VIDEO
            }
            // Defensive runtime gate: an instance pinned before capture was disabled survives. The
            // video master toggle is independent of the photo one, so honor whichever mode is bound.
            val disabled = if (isVideoMode) settings.disableVideoCapture else settings.disableCameraCapture
            if (disabled) {
                Timber.i("CameraQuickCapture: capture globally disabled (video=%b) - aborting widget tap", isVideoMode)
                toastAndFinish(R.string.widget_camera_quick_capture_target_missing)
                return@launch
            }
            val loaded = withContext(Dispatchers.IO) { loadTarget() }
            if (loaded == null) {
                Timber.w("CameraQuickCapture: no/invalid target for appWidgetId=%d", appWidgetId)
                toastAndFinish(R.string.widget_camera_quick_capture_target_missing)
                return@launch
            }
            target = loaded
            withContext(Dispatchers.Main) { ensurePermissionAndCapture() }
        }
    }

    fun onPermissionResult(granted: Boolean) {
        if (granted) {
            launchCaptureIntent()
        } else {
            toastAndFinish(R.string.camera_permission_required)
        }
    }

    fun saveState(outState: Bundle) {
        outState.putString(KEY_STAGE, stage.name)
        outState.putBoolean(KEY_VIDEO_MODE, isVideoMode)
        pendingTempFile?.absolutePath?.let { outState.putString(KEY_PENDING_TEMP_FILE, it) }
    }

    /**
     * S3803: resumes the flow in a recreated trampoline. The target is re-read from the per-widget prefs
     * rather than serialized, since that is where [start] loaded it from. A pending permission or capture
     * result is still delivered by the restored result launchers, so those stages only wait for it.
     */
    fun restoreState(savedState: Bundle) {
        stage = Stage.entries.firstOrNull { it.name == savedState.getString(KEY_STAGE) } ?: Stage.STARTING
        isVideoMode = savedState.getBoolean(KEY_VIDEO_MODE, false)
        pendingTempFile = savedState.getString(KEY_PENDING_TEMP_FILE)?.let(::File)
        when (stage) {
            Stage.STARTING -> start()
            Stage.PERMISSION, Stage.CAPTURE -> {
                coroutineScope.launch { target = withContext(Dispatchers.IO) { loadTarget() } }
            }
            Stage.NAMING -> {
                coroutineScope.launch {
                    target = withContext(Dispatchers.IO) { loadTarget() }
                    onCaptureResult(Activity.RESULT_OK)
                }
            }
            // The interrupted save may already have written the file; re-running it would duplicate it.
            Stage.SAVING -> {
                Timber.w("CameraQuickCapture: recreated mid-save - not repeating the save")
                finish()
            }
        }
    }

    /** Result from [CameraCaptureActivity]: RESULT_OK means the temp file holds the new photo. */
    fun onCaptureResult(resultCode: Int) {
        val tempFile = pendingTempFile
        if (resultCode != Activity.RESULT_OK || tempFile == null) {
            pendingTempFile = null
            coroutineScope.launch {
                withContext(Dispatchers.IO) { tempFile?.delete() }
                finish()
            }
            return
        }
        coroutineScope.launch {
            val boundTarget = target ?: withContext(Dispatchers.IO) { loadTarget() }.also { target = it }
            if (boundTarget == null) {
                pendingTempFile = null
                withContext(Dispatchers.IO) { tempFile.delete() }
                finish()
                return@launch
            }
            val settings = settingsRepository.getSettings().first()
            val defaultName = tempFile.name
            if (settings.skipCameraFilenameDialog) {
                stage = Stage.SAVING
                save(tempFile, defaultName, boundTarget)
            } else {
                withContext(Dispatchers.Main) {
                    stage = Stage.NAMING
                    showNameDialog(tempFile, defaultName, boundTarget)
                }
            }
        }
    }

    private fun ensurePermissionAndCapture() {
        if (hasCameraPermission()) {
            launchCaptureIntent()
        } else {
            stage = Stage.PERMISSION
            requestPermission()
        }
    }

    private fun launchCaptureIntent() {
        // S0545: photo and video both use the in-app CameraCaptureActivity host, so availability is a
        // pure camera-hardware question for either mode.
        if (!activity.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)) {
            toastAndFinish(R.string.camera_capture_error_no_camera_app)
            return
        }
        val extension = if (isVideoMode) ".mp4" else ".jpg"
        val kind = if (isVideoMode) CaptureFileNamer.CaptureKind.VIDEO else CaptureFileNamer.CaptureKind.PHOTO
        val fileName = CaptureFileNamer.shared.allocate(kind, extension)
        coroutineScope.launch {
            val tempFile = withContext(Dispatchers.IO) { createTemp(fileName) } ?: run {
                toastAndFinish(R.string.camera_capture_error_temp_file)
                return@launch
            }
            pendingTempFile = tempFile
            val uri = try {
                withContext(Dispatchers.IO) {
                    FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", tempFile)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Timber.e(t, "CameraQuickCapture: FileProvider.getUriForFile failed")
                withContext(Dispatchers.IO) { tempFile.delete() }
                pendingTempFile = null
                toastAndFinish(R.string.camera_capture_error_save_generic)
                return@launch
            }
            // S0754: the widget's bound target is already resolved (loadTarget() ran in start()), so the
            // in-camera header label can show it directly instead of the scratch temp-file's parent name.
            val intent = CameraCaptureContract.createIntent(
                activity,
                uri,
                tempFile.absolutePath,
                if (isVideoMode) CameraCaptureMode.VIDEO else CameraCaptureMode.PHOTO,
                destinationLabel = destinationLabel(),
            )
            stage = Stage.CAPTURE
            launchCapture(intent)
        }
    }

    // The camera folder has no resource name, and without a label the camera header would show the
    // scratch directory's name instead.
    private fun destinationLabel(): String? = when (val bound = target) {
        is CameraCaptureTarget.Resource -> bound.name
        CameraCaptureTarget.CameraFolder -> CaptureDestinationPolicy.CAMERA_FOLDER_LABEL
        null -> null
    }

    private fun showNameDialog(tempFile: File, defaultName: String, boundTarget: CameraCaptureTarget) {
        val input = EditText(activity).apply {
            setText(defaultName)
            selectAll()
        }
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.camera_capture_filename_title)
            .setView(input)
            .setPositiveButton(R.string.ok) { _, _ ->
                val name = input.text.toString().trim().ifBlank { defaultName }
                stage = Stage.SAVING
                coroutineScope.launch { save(tempFile, withCapturedExt(name, tempFile), boundTarget) }
            }
            .setNegativeButton(R.string.cancel) { _, _ -> discardTempAndFinish(tempFile) }
            .setOnCancelListener { discardTempAndFinish(tempFile) }
            .showBoundToHost(activity)
    }

    private fun discardTempAndFinish(tempFile: File) {
        coroutineScope.launch {
            withContext(Dispatchers.IO) { tempFile.delete() }
            finish()
        }
    }

    private suspend fun save(tempFile: File, name: String, boundTarget: CameraCaptureTarget) {
        val result = cameraCaptureSaver.save(tempFile, name, boundTarget) { temp, fileName, resource ->
            uploadToNetworkTarget(temp, fileName, resource)
        }
        pendingTempFile = null
        if (result is SaveResult.Success) {
            withContext(NonCancellable) {
                runCatching {
                    refreshResourceFileCounts.get().refreshLocalAndVirtualCounts(listOf(result.savedPath))
                }.onFailure { error ->
                    error.rethrowIfCancellation()
                    Timber.w(error, "CameraQuickCapture: post-capture count refresh failed")
                }
            }
        }
        withContext(Dispatchers.Main) {
            when (result) {
                is SaveResult.Success -> {
                    toast(activity.getString(R.string.camera_capture_saved, result.savedName))
                    // A redirected capture is never silent (CAPTURE-OUTPUT rule 11).
                    result.fallbackFolderLabel?.let { folder ->
                        val missed = (boundTarget as? CameraCaptureTarget.Resource)?.name
                            ?: CaptureDestinationPolicy.CAMERA_FOLDER_LABEL
                        saveFallbackNotifier.notifyForeground(folder, missed)
                    }
                    // S0469: unobtrusive confirmation that the photo also reached the clipboard.
                    if (result.copiedToClipboard) {
                        toast(activity.getString(R.string.camera_capture_copied_to_clipboard))
                    }
                }
                SaveResult.Failure.Io -> toast(activity.getString(R.string.camera_capture_error_io))
                SaveResult.Failure.Generic ->
                    toast(activity.getString(R.string.camera_capture_error_save_generic))
            }
            finish()
        }
    }

    /** Reuse the app-wide copy backend so network/cloud saves match every other transfer path. */
    private suspend fun uploadToNetworkTarget(
        tempFile: File,
        name: String,
        resource: CameraCaptureTarget.Resource,
    ): Boolean {
        val destResource = MediaResource(
            id = resource.id,
            name = resource.name,
            path = resource.path,
            type = resource.type,
        )
        val sourceResource = MediaResource(
            id = -1L,
            name = tempFile.parentFile?.name ?: "temp",
            path = tempFile.parent ?: tempFile.absolutePath,
            type = ResourceType.LOCAL,
        )
        val sourceFile = MediaFile(
            name = name,
            path = tempFile.absolutePath,
            type = if (isVideoMode) MediaType.VIDEO else MediaType.IMAGE,
            size = tempFile.length(),
            createdDate = System.currentTimeMillis(),
        )
        return fileOperationHandler.executeCopy(sourceFile, sourceResource, destResource).isSuccess
    }

    private fun loadTarget(): CameraCaptureTarget? {
        // S0912: the app-launch panel has no real appWidgetId and no target-config step - it always
        // captures to the default camera folder, so it short-circuits before the per-widget prefs lookup.
        if (appWidgetId == PANEL_APP_WIDGET_ID) {
            return CameraCaptureTarget.CameraFolder
        }
        val prefs = activity.getSharedPreferences(
            CameraQuickCaptureWidgetProvider.PREFS_NAME,
            Context.MODE_PRIVATE,
        )
        if (prefs.getBoolean(CameraQuickCaptureWidgetProvider.keyTargetIsCameraFolder(appWidgetId), false)) {
            return CameraCaptureTarget.CameraFolder
        }
        val id = prefs.getLong(CameraQuickCaptureWidgetProvider.keyTargetId(appWidgetId), -1L)
        val path = prefs.getString(CameraQuickCaptureWidgetProvider.keyTargetPath(appWidgetId), null)
        val typeName = prefs.getString(CameraQuickCaptureWidgetProvider.keyTargetType(appWidgetId), null)
        val name = prefs.getString(CameraQuickCaptureWidgetProvider.keyTargetName(appWidgetId), null)
        if (id == -1L || path.isNullOrBlank() || typeName == null) return null
        val type = runCatching { ResourceType.valueOf(typeName) }.getOrNull() ?: return null
        return CameraCaptureTarget.Resource(id = id, name = name ?: path, path = path, type = type)
    }

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(activity, android.Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    private fun createTemp(fileName: String): File? = try {
        // S0371: video temps go to DIRECTORY_MOVIES as .mp4; photos stay .jpg in DIRECTORY_PICTURES.
        val dirType = if (isVideoMode) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_PICTURES
        val dir = activity.getExternalFilesDir(dirType) ?: activity.filesDir
        File(dir, fileName).also { it.createNewFile() }
    } catch (e: Exception) {
        Timber.e(e, "CameraQuickCapture: createTemp failed")
        null
    }

    /** Ensure [name] carries the extension of the recorded temp file (.mp4 for video, .jpg for photo). */
    private fun withCapturedExt(name: String, tempFile: File): String {
        val dotExt = ".${tempFile.extension}"
        return if (name.endsWith(dotExt, ignoreCase = true)) name else "$name$dotExt"
    }

    private fun toast(message: String) {
        Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
    }

    private fun toastAndFinish(msgRes: Int) {
        toast(activity.getString(msgRes))
        finish()
    }

    companion object {
        // S0912: reserved id for the app-launch panel's quick-camera tile - AppWidgetManager never
        // assigns a negative id, and it differs from AppWidgetManager.INVALID_APPWIDGET_ID (0), so the
        // trampoline's existing "missing extra" guard still only rejects a truly absent appWidgetId.
        const val PANEL_APP_WIDGET_ID = -1000

        private const val KEY_STAGE = "camera_quick_capture_stage"
        private const val KEY_VIDEO_MODE = "camera_quick_capture_video_mode"
        private const val KEY_PENDING_TEMP_FILE = "camera_quick_capture_pending_temp_file"
    }

    private enum class Stage { STARTING, PERMISSION, CAPTURE, NAMING, SAVING }
}
