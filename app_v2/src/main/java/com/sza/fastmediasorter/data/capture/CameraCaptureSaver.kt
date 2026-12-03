package com.sza.fastmediasorter.data.capture

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import com.sza.fastmediasorter.core.clipboard.ImageClipboardWriter
import com.sza.fastmediasorter.data.common.MediaTypeUtils
import com.sza.fastmediasorter.data.local.LocalMediaScanner
import com.sza.fastmediasorter.data.transfer.UnifiedFileOperationHandler
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.model.SaveFallbackReason
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.stats.CaptureKind
import com.sza.fastmediasorter.domain.stats.StatsEvent
import com.sza.fastmediasorter.domain.stats.StatsSink
import com.sza.fastmediasorter.util.CaptureDestinationPolicy
import com.sza.fastmediasorter.util.VirtualPathUtils
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Single, Activity-free implementation of the "save a freshly captured photo into its target"
 * routing extracted from [com.sza.fastmediasorter.ui.browse.managers.BrowseCameraCaptureManager]
 * (S0369). Browse and the quick-capture home widget both delegate here so there is exactly one
 * camera-to-resource save backend.
 *
 * Routing mirrors the original Browse logic:
 * - a [CameraCaptureTarget.CameraFolder] (or any virtual/camera-like resource path) -> public
 *   `DCIM/Camera` directory + a legacy media-scanner broadcast so the gallery picks it up;
 * - a LOCAL [CameraCaptureTarget.Resource] -> direct copy under the resource root, SAF tree included;
 * - an SMB/SFTP/FTP/CLOUD resource -> the caller-supplied [upload] strategy (the network/cloud
 *   copy backends are context-specific and stay outside this Singleton).
 *
 * A destination that refuses the write, by answering or by throwing, hands over to the camera folder
 * and the camera folder to Download; the result names the folder the capture landed in (S5183, S5187,
 * CAPTURE-OUTPUT rules 9 to 11).
 *
 * The temp file is deleted once the save attempt finishes, success or failure - identical to the
 * pre-refactor behaviour - except after a failure the caller asked to keep it for, and when it is
 * the only copy left: neither the camera folder nor Download took it, including the local rescue of
 * a save whose caller scope was cancelled (S3916). Then it stays on disk.
 */
@Singleton
class CameraCaptureSaver @Inject constructor(
    @ApplicationContext private val context: Context,
    // S0465: every on-device write goes through the MediaStore-aware capture writer so public
    // collections (DCIM/Camera) do not fail with EACCES on API 29+ scoped storage; S3746:
    // the same writer picks a free name so an existing file is never replaced.
    private val localCaptureDestinationWriter: LocalCaptureDestinationWriter,
    // S0473: usage-statistics sink. Fire-and-forget; no-ops when collection is disabled.
    private val statsSink: StatsSink,
    // S0469: optional "copy captured photo to system clipboard" modifier, gated on a settings flag.
    private val settingsRepository: SettingsRepository,
    private val imageClipboardWriter: ImageClipboardWriter,
    private val fileOperationHandler: UnifiedFileOperationHandler,
) {

    /**
     * Persist [tempFile] under [target] as [name].
     *
     * @param keepTempOnFailure leaves [tempFile] on disk when nothing was written, for a caller that
     *   still has another destination to try and would otherwise lose the only copy.
     * @param upload invoked only for network/cloud resource targets; returns true on a successful
     *   transfer. Local and camera-folder targets never call it. Its `name` is free in the target
     *   folder and may differ from [name] by the CAPTURE-OUTPUT ordinal.
     * @return a [SaveResult] carrying the on-disk/remote path on success (for an optional
     *   open-for-editing follow-up) or a failure category mapped by the caller to a user message.
     */
    suspend fun save(
        tempFile: File,
        name: String,
        target: CameraCaptureTarget,
        keepTempOnFailure: Boolean = false,
        upload: suspend (tempFile: File, name: String, resource: CameraCaptureTarget.Resource) -> Boolean,
    ): SaveResult = withContext(Dispatchers.IO) {
        // S1573: the saver owns its dispatcher rather than inheriting the caller's. Every production
        // entry point reaches it from lifecycleScope.launch, i.e. Dispatchers.Main.immediate, which
        // left the settings read, the media-scanner broadcast, the whole network upload and the
        // temp-file delete on the main thread - StrictMode reported the last of those. withContext
        // returns to the caller's context, so the post-save UI work keeps running on Main unchanged.
        Timber.i(
            "CameraCaptureSaver: save ENTRY tempFile=%s name=%s target=%s savedPath=%s",
            tempFile.absolutePath,
            name,
            target,
            resolveSavedPath(target, name),
        )
        // S0469: a captured photo can additionally be placed on the system clipboard. Done before the
        // temp file is deleted, gated to images only (the same saver also handles video capture), and
        // additive - it never alters the save routing/result below (strategic goal 4).
        val copiedToClipboard = maybeCopyToClipboard(tempFile, name)
        var failure: SaveResult.Failure? = null
        var keepTempFile = keepTempOnFailure
        val written = try {
            writeToTarget(tempFile, name, target, upload)
                .also { keepTempFile = it.path == null && (keepTempOnFailure || it.onlyCopy) }
        } catch (e: CancellationException) {
            // S3916: the host scope died mid-save (the network strategies swallow it and the local
            // fallback's withContext is what throws). The temp file is the only copy, so rescue it
            // locally before the cancellation propagates, and keep it when even that write failed.
            val rescued = withContext(NonCancellable) { saveToDefaultFolder(tempFile, name).path }
            Timber.w("CameraCaptureSaver: save cancelled name=%s rescuedTo=%s", name, rescued)
            keepTempFile = rescued == null
            throw e
        } catch (e: IOException) {
            Timber.e(e, "CameraCaptureSaver: save IO error target=%s", target)
            failure = SaveResult.Failure.Io
            Written(path = null)
        } catch (e: Exception) {
            Timber.e(e, "CameraCaptureSaver: save FAILED target=%s", target)
            failure = SaveResult.Failure.Generic
            Written(path = null)
        } finally {
            deleteTempUnlessOnlyCopy(tempFile, keepTempFile)
        }
        val savedPath = written.path
        Timber.i("CameraCaptureSaver: save EXIT success=%b name=%s", savedPath != null, name)
        if (savedPath != null) {
            statsSink.record(StatsEvent.Capture(captureKindOf(name)))
            SaveResult.Success(
                savedPath,
                copiedToClipboard = copiedToClipboard,
                fallbackReason = written.fallbackReason,
                fallbackFolderLabel = written.fallbackFolderLabel,
                savedName = written.name ?: name,
            )
        } else {
            failure ?: SaveResult.Failure.Generic
        }
    }

    /**
     * Where one write attempt landed; a null [path] means nothing was written, and [onlyCopy] then says
     * the temp file must survive. [fallbackFolderLabel] is set together with [fallbackReason].
     */
    private data class Written(
        val path: String?,
        val fallbackReason: SaveFallbackReason? = null,
        val fallbackFolderLabel: String? = null,
        val onlyCopy: Boolean = false,
        // The name the file really got; null when it is the requested one.
        val name: String? = null,
    )

    private suspend fun writeToTarget(
        tempFile: File,
        name: String,
        target: CameraCaptureTarget,
        upload: suspend (tempFile: File, name: String, resource: CameraCaptureTarget.Resource) -> Boolean,
    ): Written = if (target is CameraCaptureTarget.Resource && !isVirtualCameraTarget(target.path)) {
        writeToResource(tempFile, name, target, upload)
    } else {
        saveToDefaultFolder(tempFile, name)
    }

    private suspend fun writeToResource(
        tempFile: File,
        name: String,
        target: CameraCaptureTarget.Resource,
        upload: suspend (tempFile: File, name: String, resource: CameraCaptureTarget.Resource) -> Boolean,
    ): Written = when (target.type) {
        ResourceType.LOCAL -> saveToChosenFolder(tempFile, name, target.path)
        ResourceType.SMB, ResourceType.SFTP, ResourceType.FTP, ResourceType.CLOUD ->
            // S0522: the network/cloud upload failed (unreachable or write error). Save to the
            // camera folder instead of dropping the capture; the caller surfaces the redirect
            // to the user.
            uploadUnderFreeName(tempFile, name, target, upload)
                ?: saveToDefaultFolder(tempFile, name, SaveFallbackReason.ResourceWriteFailed)
        // S1861: a capture is written here and handed to the transfer queue as a separate step - the
        // camera path must not block on a bridge that may be down. Unlike the stream branch this
        // cannot throw: a watch target is writable, so the branch is reachable and a throw would be
        // a crash.
        ResourceType.WEAR_WATCH ->
            saveToDefaultFolder(tempFile, name, SaveFallbackReason.ResourceUnavailable)
        ResourceType.HTTP_STREAM, ResourceType.RTSP_STREAM ->
            throw IllegalArgumentException(
                "Cannot save a capture to an internet stream target: ${target.type}"
            )
    }

    /**
     * CAPTURE-OUTPUT rules 5 and 6: the upload runs under a name the destination folder does not hold.
     * Null when nothing was sent; a folder that cannot be asked has refused the write.
     */
    private suspend fun uploadUnderFreeName(
        tempFile: File,
        name: String,
        target: CameraCaptureTarget.Resource,
        upload: suspend (tempFile: File, name: String, resource: CameraCaptureTarget.Resource) -> Boolean,
    ): Written? = fileOperationHandler.findFreeName(target.path, name).getOrNull()
        ?.takeIf { isUploaded(tempFile, it, target, upload) }
        ?.let { Written(resolveSavedPath(target, it), name = it) }

    /** A transfer backend that throws has refused the write as much as one that answers false. */
    // Each backend raises its own exception types, and none of them may end the walk.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun isUploaded(
        tempFile: File,
        name: String,
        target: CameraCaptureTarget.Resource,
        upload: suspend (tempFile: File, name: String, resource: CameraCaptureTarget.Resource) -> Boolean,
    ): Boolean = try {
        upload(tempFile, name, target)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.e(e, "CameraCaptureSaver: upload threw target=%s", target)
        false
    }

    /** The chosen on-device folder, a SAF tree included; a refusal moves on to the default folders. */
    private suspend fun saveToChosenFolder(tempFile: File, name: String, rootPath: String): Written =
        writeOrNull(name, rootPath) { localCaptureDestinationWriter.writeCapture(tempFile, rootPath, name) }
            ?.let { Written(it.location, name = it.displayName) }
            ?: saveToDefaultFolder(tempFile, name, SaveFallbackReason.ResourceWriteFailed)

    /**
     * S0469: when the capture is a photo and the clipboard option is on, place the encoded image file
     * on the system clipboard verbatim. Returns true only when the copy succeeded so callers can show
     * a confirmation. Video/audio captures are excluded by the [MediaType.IMAGE] gate.
     */
    private suspend fun maybeCopyToClipboard(tempFile: File, name: String): Boolean {
        if (MediaTypeUtils.getMediaType(name) != MediaType.IMAGE) return false
        val enabled = settingsRepository.getSettings().first().cameraCaptureCopyToClipboard
        if (!enabled) return false
        return imageClipboardWriter.copyImageFile(tempFile)
    }

    /** Pre-compute where the file ends up, matching the original Browse path resolution exactly. */
    private fun resolveSavedPath(target: CameraCaptureTarget, name: String): String = when (target) {
        is CameraCaptureTarget.CameraFolder -> File(cameraDir(), name).absolutePath
        is CameraCaptureTarget.Resource -> when {
            isVirtualCameraTarget(target.path) -> File(cameraDir(), name).absolutePath
            else -> target.path.trimEnd('/') + '/' + name
        }
    }

    private fun isVirtualCameraTarget(path: String): Boolean =
        VirtualPathUtils.isVirtualPath(path) ||
            path == LocalMediaScanner.VIRTUAL_PATH_ALL_VIDEO ||
            path == LocalMediaScanner.VIRTUAL_PATH_ALL_IMAGES ||
            path == LocalMediaScanner.VIRTUAL_PATH_CAMERA_PHOTOS

    /**
     * Photos and videos share the camera folder (CAPTURE-OUTPUT rule 9), which is also where a capture
     * lands when its resource cannot be written. A camera folder that refuses the write hands over to
     * Download, rule 9's only fallback.
     *
     * @param redirect why the camera folder was not the caller's first choice; null when it was.
     */
    private suspend fun saveToDefaultFolder(
        tempFile: File,
        name: String,
        redirect: SaveFallbackReason? = null,
    ): Written {
        val inCameraFolder = writeToDevice(tempFile, cameraDir(), name)
        val file = inCameraFolder
            ?: writeToDevice(tempFile, CaptureDestinationPolicy.downloadsDirectory(), name)
            ?: return Written(path = null, onlyCopy = true)
        val path = file.absolutePath
        // Pre-Q the writer routes public folders through FileOutputStream, so the gallery still needs
        // the legacy scan broadcast. On Q+ MediaStore already indexes the file; the broadcast is a
        // harmless no-op against the same path.
        @Suppress("DEPRECATION")
        context.sendBroadcast(Intent(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE, Uri.fromFile(File(path))))
        return when {
            inCameraFolder == null -> Written(
                path = path,
                fallbackReason = redirect ?: SaveFallbackReason.ResourceWriteFailed,
                fallbackFolderLabel = CaptureDestinationPolicy.DOWNLOADS_FOLDER_LABEL,
                name = file.name,
            )
            redirect != null ->
                Written(path, redirect, CaptureDestinationPolicy.CAMERA_FOLDER_LABEL, name = file.name)
            else -> Written(path, name = file.name)
        }
    }

    /**
     * S0465: write [tempFile] into the public folder [dir] through the MediaStore-aware capture
     * writer, which publishes DCIM/Camera via MediaStore on API 29+ where a direct
     * `File.copyTo` failed with EACCES. Returns the file under the name the writer chose
     * (S3746: a free one, never an overwrite), or null on failure.
     */
    private suspend fun writeToDevice(tempFile: File, dir: File, name: String): File? =
        writeOrNull(name, dir.absolutePath) {
            localCaptureDestinationWriter.writeCapture(tempFile, dir.absolutePath, name)
        }?.let { File(dir, it.displayName) }

    /** Runs one folder's write; null means this folder said no and the next one must still be tried. */
    private suspend fun <T> writeOrNull(name: String, folder: String, write: suspend () -> Result<T>): T? {
        // The media store and a document provider also refuse a write by throwing. Cancellation is an
        // IllegalStateException, so it goes first.
        val attempt = try {
            write()
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            Result.failure(e)
        } catch (e: SecurityException) {
            Result.failure(e)
        } catch (e: IllegalArgumentException) {
            Result.failure(e)
        } catch (e: IllegalStateException) {
            Result.failure(e)
        }
        return attempt
            .onFailure { e -> Timber.e(e, "capture save: write failed for %s in %s", name, folder) }
            .getOrNull()
    }

    /**
     * S0473: this saver is media-agnostic, so a completed capture is classified by the output file
     * name - a video extension counts as a recorded video, otherwise a photo.
     */
    private fun captureKindOf(name: String): CaptureKind =
        if (MediaTypeUtils.getMediaType(name) == MediaType.VIDEO) CaptureKind.VIDEO else CaptureKind.PHOTO

    private fun deleteTempUnlessOnlyCopy(tempFile: File, onlyCopy: Boolean) {
        if (!onlyCopy) tempFile.delete()
    }

    private fun cameraDir(): File =
        File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), "Camera")
}

/**
 * Where a captured photo should be saved. Decouples [CameraCaptureSaver] from the full
 * `MediaResource`/`ResourceEntity` models so both Browse and the widget can map their own state in.
 */
sealed interface CameraCaptureTarget {

    /** Explicit "device camera folder" pseudo-target (DCIM/Camera), not a virtual aggregate. */
    data object CameraFolder : CameraCaptureTarget

    /** A real, writable resource. A virtual/camera-like [path] is still routed to DCIM/Camera. */
    data class Resource(
        val id: Long,
        val name: String,
        val path: String,
        val type: ResourceType,
    ) : CameraCaptureTarget
}

/** Outcome of a [CameraCaptureSaver.save] call. */
sealed interface SaveResult {

    /**
     * Saved successfully; [savedPath] is the final local/remote location (for open-for-editing).
     * [copiedToClipboard] is true when the S0469 option additionally placed the photo on the clipboard.
     */
    data class Success(
        val savedPath: String,
        val copiedToClipboard: Boolean = false,
        // S0522: non-null when the first destination could not be written and the capture was
        // redirected to a local default folder; the caller turns this into a user notification.
        val fallbackReason: SaveFallbackReason? = null,
        // The default folder the redirected capture landed in; set together with [fallbackReason].
        val fallbackFolderLabel: String? = null,
        // The name the file really got; it carries the CAPTURE-OUTPUT ordinal when the requested one
        // was taken, so this is the name the user is shown.
        val savedName: String = savedPath.substringAfterLast('/'),
    ) : SaveResult

    sealed interface Failure : SaveResult {
        /** I/O error during copy/upload - caller shows the I/O-specific message. */
        data object Io : Failure

        /** Any other failure - caller shows the generic save-error message. */
        data object Generic : Failure
    }
}
