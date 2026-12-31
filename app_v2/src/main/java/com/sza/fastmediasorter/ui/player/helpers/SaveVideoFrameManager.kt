package com.sza.fastmediasorter.ui.player.helpers

import android.graphics.Bitmap
import android.os.Build
import android.os.Environment
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.util.errorUnlessCancellation
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.transfer.local.LocalDestinationClassifier
import com.sza.fastmediasorter.data.transfer.local.LocalDestinationWriter
import com.sza.fastmediasorter.domain.files.copyUnderFreeName
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.SaveFallbackReason
import com.sza.fastmediasorter.domain.usecase.FileOperationResult
import com.sza.fastmediasorter.domain.usecase.FileOperationUseCase
import com.sza.fastmediasorter.ui.player.PlayerActivity
import com.sza.fastmediasorter.util.CaptureDestinationPolicy
import com.sza.fastmediasorter.util.CaptureFileNamer
import com.sza.fastmediasorter.util.ExifTimeWriter
import com.sza.fastmediasorter.util.PngTimeChunk
import com.sza.fastmediasorter.utils.MediaStoreNotifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

private const val SNAPSHOT_DIR = "snapshots"
private const val JPEG_QUALITY = 85 // standard quality for JPEG frame saves

/**
 * Handles "Save Frame" in the video player:
 * 1. Captures the current frame from the TextureView inside PlayerView.
 * 2. Writes a PNG or JPEG to a temp file in cacheDir/snapshots/.
 * 3. Copies the file to the configured destination resource via [FileOperationUseCase],
 *    which supports ALL resource types: Local, SMB, SFTP, FTP, Google Drive, Dropbox, OneDrive.
 * 4. Falls back to Pictures/Frames (CAPTURE-OUTPUT default) if no destination is configured or copy fails.
 * 5. Shows a Toast with the actual save location or an error.
 *
 * Format: JPG (85% quality, default) or PNG (lossless) - controlled by videoSnapshotFormat setting.
 */
class SaveVideoFrameManager(
    private val activity: PlayerActivity,
    private val fileOperationUseCase: FileOperationUseCase,
    private val imageClipboardWriter: com.sza.fastmediasorter.core.clipboard.ImageClipboardWriter,
    private val localDestinationClassifier: LocalDestinationClassifier,
    private val localDestinationWriter: LocalDestinationWriter
) {

    /**
     * Entry point: capture the current video frame and save it to the configured destination.
     * Must be called from the main thread (UI coroutine scope).
     */
    fun saveCurrentFrame() {
        // Capture bitmap synchronously on main thread (TextureView requires it)
        val bitmap = captureFrame()
        if (bitmap == null) {
            showToast(activity.getString(R.string.save_frame_no_video), Toast.LENGTH_LONG)
            return
        }

        activity.lifecycleScope.launch {
            var tempFile: File? = null
            try {
                // Load settings in coroutine (suspends on IO, avoids blocking UI thread)
                val settings = activity.playerHostFactory.settingsRepository.getSettings().first()
                val useJpeg = settings.videoSnapshotFormat == "JPG"
                val extension = if (useJpeg) ".jpg" else ".png"
                // CAPTURE-OUTPUT rule 16: a PNG's tIME chunk must hold the second the name was formed from.
                val captureMillis = System.currentTimeMillis()
                val fileName = CaptureFileNamer.shared.allocate(
                    CaptureFileNamer.CaptureKind.VIDEO_FRAME,
                    extension,
                    timestampMillis = captureMillis,
                )
                val allocatedTempFile = writeTempFile(bitmap, fileName, useJpeg, captureMillis)
                tempFile = allocatedTempFile

                val configured = saveToConfiguredResource(settings.videoSnapshotResourceId, allocatedTempFile, fileName)
                val savedLocation = configured.savedLocation

                val finalMessage = if (savedLocation != null) {
                    activity.getString(R.string.save_frame_saved_to_resource, savedLocation)
                } else {
                    val folderLabel = saveToDefaultFolder(allocatedTempFile, fileName)
                    configured.fallbackReason?.let { reason ->
                        activity.saveFallbackNotifier.notify(
                            reason = reason,
                            folderLabel = folderLabel,
                            resourceName = configured.resourceName,
                            background = false,
                        )
                    }
                    activity.getString(R.string.save_frame_saved_to_resource, folderLabel)
                }

                // S0470: when enabled, also place the saved frame on the system clipboard.
                // Copy the encoded tempFile verbatim (no re-encode) so the pasted image matches the
                // saved frame's format/quality. Runs before delete and never replaces the save above.
                val copiedToClipboard = if (settings.videoFrameCopyToClipboard) {
                    imageClipboardWriter.copyImageFile(allocatedTempFile)
                } else {
                    false
                }

                showToast(finalMessage)
                if (copiedToClipboard) {
                    showToast(activity.getString(R.string.video_frame_copied_to_clipboard))
                }
            } catch (t: Throwable) {
                t.rethrowIfCancellation()
                if (t is OutOfMemoryError) {
                    Timber.e(t, "SaveVideoFrameManager: OutOfMemoryError during save")
                    showToast(activity.getString(R.string.save_frame_error), Toast.LENGTH_LONG)
                } else {
                    Timber.e(t, "SaveVideoFrameManager: unexpected error saving frame")
                    showToast(activity.getString(R.string.save_frame_error), Toast.LENGTH_LONG)
                }
            } finally {
                // NonCancellable: a closed player cancels this scope, and the temp frame must still go.
                withContext(NonCancellable + Dispatchers.IO) { tempFile?.delete() }
            }
        }
    }

    // ── Private helpers ───────────────────────────────────────────────────────

    /** Captures the current TextureView-backed frame on the main thread. */
    /**
     * [fallbackReason] is set only when a configured network destination could not take the frame (S0522),
     * so the user is told about a redirect they did not choose, never about an unset destination.
     */
    private data class ConfiguredSave(
        val savedLocation: String?,
        val fallbackReason: SaveFallbackReason? = null,
        val resourceName: String = "",
    )

    private suspend fun saveToConfiguredResource(resourceId: Long?, tempFile: File, fileName: String): ConfiguredSave {
        val resource = resourceId?.let { id ->
            activity.viewModel.getDestinationsUseCase.invoke().first().find { it.id == id }
        }
        if (resource == null) {
            if (resourceId != null) {
                Timber.w("SaveVideoFrameManager: resource id=%s not found, using the default folder", resourceId)
            }
            return ConfiguredSave(savedLocation = null)
        }
        val isNetwork = resource.type.isNetworkResource
        val result = if (isNetwork && !activity.networkStateMonitor.canReach(resource.type)) {
            // S0522: transport down - skip the doomed copy and fall back to the default folder.
            Timber.w("SaveVideoFrameManager: '%s' unreachable, using the default folder", resource.name)
            ConfiguredSave(null, SaveFallbackReason.ResourceUnavailable)
        } else {
            val saved = trySaveToResource(tempFile, resource, fileName)
            val reason = if (saved == null && isNetwork) SaveFallbackReason.ResourceWriteFailed else null
            ConfiguredSave(saved, reason)
        }
        return result.copy(resourceName = resource.name)
    }

    private fun captureFrame(): Bitmap? {
        val playerView = activity.activityBinding.playerView
        // Without explicit dimensions TextureView returns the on-screen size, not the video's resolution.
        val size = PlayerTextureFrameCapture.nativeFrameSize(playerView.player?.videoSize)
        val bitmap = PlayerTextureFrameCapture.capture(playerView, size?.first, size?.second) { failure ->
            Timber.e(failure, "SaveVideoFrameManager: getBitmap() failed")
            if (failure is OutOfMemoryError) {
                showToast(activity.getString(R.string.save_frame_error), Toast.LENGTH_LONG)
            }
        }
        if (bitmap == null) {
            Timber.w("SaveVideoFrameManager: TextureView frame unavailable")
        }
        return bitmap
    }

    /** Saves the bitmap to a temp file in cacheDir/snapshots/ in the requested format. */
    private suspend fun writeTempFile(
        bitmap: Bitmap,
        fileName: String,
        useJpeg: Boolean,
        captureMillis: Long,
    ): File = withContext(Dispatchers.IO) {
        val dir = File(activity.cacheDir, SNAPSHOT_DIR).also { it.mkdirs() }
        val tempFile = File(dir, fileName)
        FileOutputStream(tempFile).use { out ->
            if (useJpeg) {
                // 85% quality - good balance of file size and visual fidelity for JPEG
                bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
            } else {
                PngTimeChunk.writePng(bitmap, captureMillis, out)
            }
        }
        if (useJpeg) {
            ExifTimeWriter.writeCaptureTime(tempFile, captureMillis)
        }
        tempFile
    }

    /**
     * Copies [tempFile] to [resource] using [FileOperationUseCase], which handles all
     * resource types: Local, SMB, SFTP, FTP, Google Drive, Dropbox, OneDrive.
     * Returns the resource display name on success, null on any failure (triggers the default-folder fallback).
     */
    private suspend fun trySaveToResource(
        tempFile: File,
        resource: MediaResource,
        fileName: String
    ): String? = withContext(Dispatchers.IO) {
        try {
            // FileOperationUseCase detects the destination scheme (smb/sftp/ftp/cloud/local)
            // and routes to the correct protocol handler automatically.
            // Source is always the local temp file; destination is the resource folder path.
            // CAPTURE-OUTPUT rules 5-6: a name the destination folder already holds is never replaced.
            val copy = fileOperationUseCase.copyUnderFreeName(tempFile, File(resource.path), fileName)
            // The default-folder fallback reads the temp file under its own name.
            if (copy.file != tempFile && !copy.file.renameTo(tempFile)) {
                Timber.w("SaveVideoFrameManager: temp frame kept the name %s", copy.file.name)
            }
            when (val result = copy.result) {
                is FileOperationResult.Success -> if (copy.isCopied) {
                    Timber.i("SaveVideoFrameManager: frame saved to resource '${resource.name}'")
                    resource.name
                } else {
                    Timber.w("SaveVideoFrameManager: no free name in '${resource.name}' for $fileName")
                    null
                }
                is FileOperationResult.AuthenticationRequired -> {
                    // Cloud token expired - user must re-authenticate; don't silently redirect to the default folder
                    Timber.w("SaveVideoFrameManager: auth required for '${resource.name}' (${result.provider})")
                    null
                }
                is FileOperationResult.Failure -> {
                    Timber.e("SaveVideoFrameManager: copy failed for '${resource.name}': ${result.error}")
                    null
                }
                else -> {
                    Timber.w(
                        "SaveVideoFrameManager: unexpected result ${result::class.simpleName} for '${resource.name}'"
                    )
                    null
                }
            }
        } catch (e: Exception) {
            e.errorUnlessCancellation("SaveVideoFrameManager: exception copying to '${resource.name}'")
            null
        }
    }

    /**
     * Saves [tempFile] into the default frame folder (Pictures/Frames, or Downloads when that cannot
     * be created) through the shared local destination writer, under a name that is free there
     * (CAPTURE-OUTPUT rule 5). Returns the folder label shown to the user. Throws on failure so the
     * caller's catch reports it.
     */
    private suspend fun saveToDefaultFolder(tempFile: File, fileName: String): String = withContext(Dispatchers.IO) {
        val dir = CaptureDestinationPolicy.resolveFrameDestination(null)
        val finalName = CaptureFileNamer.freeNameIn(dir, fileName)
        val targetPath = File(dir, finalName).absolutePath
        val category = localDestinationClassifier.classify(targetPath)
        val sink = localDestinationWriter.open(category, overwrite = true).getOrElse { e ->
            Timber.e(e, "SaveVideoFrameManager: failed to open sink for %s", targetPath)
            throw e
        }
        try {
            FileInputStream(tempFile).use { input -> input.copyTo(sink.outputStream) }
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            sink.abort()
            Timber.e(e, "SaveVideoFrameManager: failed to write frame to %s", targetPath)
            throw e
        }
        val savedPath = sink.commit().getOrElse { e ->
            Timber.e(e, "SaveVideoFrameManager: failed to commit sink for %s", targetPath)
            throw e
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            // Pre-Q the writer lands a plain file the system has not indexed; the manual scan
            // makes it visible. On Q+ the MediaStore publish already indexes it.
            MediaStoreNotifier.notifyFile(activity, savedPath, "save-frame")
        }
        Timber.i("SaveVideoFrameManager: frame saved as %s", targetPath)
        folderLabel(dir)
    }

    // "Pictures/Frames" reads better than a bare "Frames"; a Downloads fallback is shown by its own name.
    private fun folderLabel(dir: File): String {
        val parent = dir.parentFile?.name
        return if (parent == Environment.DIRECTORY_PICTURES) "$parent/${dir.name}" else dir.name
    }

    // Toast renders in a system overlay, immune to view hierarchy and edge-to-edge insets -
    // critical for full-screen video player where Snackbar anchor is off-screen.
    private fun showToast(message: String, duration: Int = Toast.LENGTH_SHORT) {
        Toast.makeText(activity, message, duration).show()
    }
}
