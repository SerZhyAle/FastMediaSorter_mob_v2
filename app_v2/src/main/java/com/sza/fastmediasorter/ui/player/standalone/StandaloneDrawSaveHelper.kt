package com.sza.fastmediasorter.ui.player.standalone

import android.content.ContentResolver
import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.RectF
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.LifecycleCoroutineScope
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.storage.openSyncedOutputStream
import com.sza.fastmediasorter.core.util.errorUnlessCancellation
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.usecase.MergeDrawOverlayUseCase
import com.sza.fastmediasorter.ui.player.contracts.PlayerActionHost
import com.sza.fastmediasorter.ui.player.helpers.DrawCropCompositor
import com.sza.fastmediasorter.ui.player.helpers.DrawImageFormat
import com.sza.fastmediasorter.ui.player.helpers.DrawKeepExportHelper
import com.sza.fastmediasorter.ui.player.helpers.DrawSaveCompositor
import com.sza.fastmediasorter.ui.player.helpers.DrawSaveReplaceability
import com.sza.fastmediasorter.ui.player.helpers.ImageDrawOverlayManager
import com.sza.fastmediasorter.ui.player.helpers.ImageEditorFileNamer
import com.sza.fastmediasorter.ui.player.helpers.ScreenRotationManager
import com.sza.fastmediasorter.ui.player.helpers.WriteConsentKind
import com.sza.fastmediasorter.ui.player.helpers.WriteConsentOptions
import com.sza.fastmediasorter.ui.player.helpers.WriteConsentRequest
import com.sza.fastmediasorter.util.ContentUriOverwriter
import com.sza.fastmediasorter.util.InPlaceFileReplacer
import com.sza.fastmediasorter.util.image.ImageMetadataReader
import com.sza.fastmediasorter.util.image.ImageSaveBlock
import com.sza.fastmediasorter.util.image.MediaStoreWriteConsent
import com.sza.fastmediasorter.utils.MediaStoreNotifier
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File

/**
 * S0410: drives the shared [ImageDrawOverlayManager] for the standalone image viewer. The standalone
 * host has no resource/folder context, so by default every draw save is a save-as: the base image and
 * the draw overlay are merged and written to a NEW file in Pictures (the source URI is never touched).
 * Mirrors the in-app PlayerDrawingSaveHelper merge/crop pipeline without its staging/resource paths.
 *
 * S0837: for the screenshot OPEN_IN_DRAW gesture the host supplies [getOverwriteTargetUri]. When it
 * returns a URI a DEFAULT save (no chosen filename) overwrites that source in place instead of writing
 * a new file; an explicit "Save as.." (chosen filename) still writes a new file.
 */
// One host wiring point: every parameter is a view or a callback only the owning activity can supply.
@Suppress("LongParameterList")
class StandaloneDrawSaveHelper(
    private val activity: AppCompatActivity,
    imageContainer: ViewGroup,
    toolbarRoot: View,
    screenRotationManager: ScreenRotationManager,
    hasAccelerometer: Boolean,
    keepExportHelper: DrawKeepExportHelper,
    private val mergeDrawOverlayUseCase: MergeDrawOverlayUseCase,
    private val lifecycleScope: LifecycleCoroutineScope,
    private val getCurrentFile: () -> MediaFile?,
    private val getDisplayedBitmap: () -> Bitmap?,
    private val getImageDisplayRect: () -> RectF,
    // S0679 - swap the standalone image view to the cropped working composite.
    private val setDisplayedBitmap: (Bitmap) -> Unit,
    private val onDelete: () -> Unit,
    // S0676: notify the host when draw mode enters (true) / leaves (false) so it can hide / restore the
    // Copy/Move bottom panels, mirroring the in-app PlayerImmersiveModeManager. No-op by default.
    private val onDrawModeChanged: (Boolean) -> Unit = {},
    // S0837: source URI to overwrite on a default save (screenshot flow); null keeps save-as-new.
    private val getOverwriteTargetUri: () -> Uri? = { null },
    private val ioDispatcher: CoroutineDispatcher,
) {
    private companion object {
        const val URI_BACKUP_DIR = "draw_backup"
    }

    private val saveCompositor = DrawSaveCompositor(activity, mergeDrawOverlayUseCase)

    private val manager = ImageDrawOverlayManager(
        activity = activity,
        imageContainer = imageContainer,
        screenRotationManager = screenRotationManager,
        hasAccelerometer = hasAccelerometer,
        keepExportHelper = keepExportHelper,
    )

    init {
        manager.baseBitmapProvider = getDisplayedBitmap
        manager.saveBlockResolver = ::resolveSaveBlock
        manager.bindToolbar(toolbarRoot)
        manager.editModeCallback = { mode ->
            onDrawModeChanged(mode == com.sza.fastmediasorter.ui.player.state.PlayerImageEditMode.DRAW)
        }
        manager.actionCallback = object : ImageDrawOverlayManager.DrawOverlayActionCallback {
            override fun onSaveRequested(overlayBitmap: Bitmap) = save(overlayBitmap, null, close = false)
            override fun onSaveAndCloseRequested(overlayBitmap: Bitmap) = save(overlayBitmap, null, close = true)

            // The standalone draw toolbar has no share / save-and-share button; if ever reached, fall
            // back to a plain save so the drawing is never silently lost.
            override fun onSaveAndShareRequested(overlayBitmap: Bitmap) = save(overlayBitmap, null, close = false)
            override fun onShareRequested(overlayBitmap: Bitmap) = save(overlayBitmap, null, close = false)
            override fun onCancelRequested() {
                manager.exitDrawMode(save = false)
                saveCompositor.discardSource()
            }
            override fun onDeleteRequested() {
                if (isStillOnSessionFile()) onDelete()
            }
            override fun isSessionFileShown(): Boolean = isStillOnSessionFile()
        }
        manager.saveCallback = object : ImageDrawOverlayManager.DrawOverlaySaveCallback {
            override fun onSaveRequested(overlayBitmap: Bitmap, filename: String) =
                save(overlayBitmap, filename, close = false)
        }
        // S0679 - draw-editor crop tool (mirrors the in-app PlayerDrawingSaveHelper wiring).
        val cropCompositor = DrawCropCompositor(saveCompositor, mergeDrawOverlayUseCase)
        manager.cropApplyCallback = { normalizedRect, viewW, viewH ->
            applyCrop(cropCompositor, normalizedRect, viewW, viewH)
        }
    }

    fun enterDrawMode() {
        manager.currentFile = getCurrentFile()
        manager.enterDrawMode()
    }

    private fun resolveSaveBlock(file: MediaFile): ImageSaveBlock? {
        // Without an overwrite target URI, standalone Save creates a new file in Pictures and never overwrites.
        val overwriteUri = getOverwriteTargetUri() ?: return null
        return DrawSaveReplaceability.blockFor(
            path = overwriteUri.toString(),
            displayName = file.name,
            openContentHeader = { uri -> DrawSaveReplaceability.probeContentHeader(activity.contentResolver, uri) },
            canRequestWriteConsent = { path -> MediaStoreWriteConsent.findConsentUriIfNeeded(activity, path) != null },
        )
    }

    fun onWriteConsentFinished(close: Boolean) {
        if (manager.isDrawModeActive) {
            manager.exitDrawMode(save = false)
        }
        saveCompositor.discardSource()
        if (close) activity.finish()
    }

    /** True if draw mode was active and consumed the back press. */
    fun handleBackPress(): Boolean = manager.handleBackPress()

    val isDrawModeActive: Boolean get() = manager.isDrawModeActive

    // The strokes belong to the file the editor was opened on; on any other one a save would rewrite it.
    private fun isStillOnSessionFile(): Boolean {
        val unchanged = manager.currentFile?.path == getCurrentFile()?.path
        if (!unchanged) {
            Timber.w("Standalone draw session file changed")
            Toast.makeText(activity, R.string.draw_save_file_changed, Toast.LENGTH_LONG).show()
        }
        return unchanged
    }

    private fun save(overlay: Bitmap, filename: String?, close: Boolean) {
        if (!isStillOnSessionFile()) return
        val base = getDisplayedBitmap() ?: run {
            // Base bitmap unavailable (image not yet loaded or load failed). The strokes stay: the
            // editor's close, with its unsaved question, is always a way out.
            Timber.w("Standalone draw save: base bitmap null")
            Toast.makeText(activity, R.string.draw_overlay_save_failed, Toast.LENGTH_SHORT).show()
            return
        }
        val sourceName = getCurrentFile()?.name?.takeIf { it.isNotBlank() } ?: "drawing.png"
        // S0837: a default save (no chosen filename) overwrites the launched screenshot in place, when
        // the editor can encode its format; "Save as.." (filename != null) always writes a new file.
        val sourceFormat = DrawImageFormat.of(sourceName)
        val overwriteUri = if (filename == null && sourceFormat != null) getOverwriteTargetUri() else null
        val target = DrawImageFormat.targetFor(newFileName(filename, sourceName))
        val format = sourceFormat?.takeIf { overwriteUri != null } ?: target.format
        val displayRect = getImageDisplayRect()
        lifecycleScope.launch {
            if (overwriteUri != null) {
                val current = getCurrentFile()
                val block = current?.let { withContext(Dispatchers.IO) { resolveSaveBlock(it) } }
                if (block != null) {
                    manager.applySaveBlock(block)
                    Toast.makeText(activity, block.reason, Toast.LENGTH_LONG).show()
                    if (block != ImageSaveBlock.MISSING) {
                        manager.promptSaveAs { name -> save(overlay, name, close) }
                    }
                    return@launch
                }
            }
            // Wrap the whole pipeline: a crop-geometry edge case, a merge failure, or a scoped-storage
            // write denial must surface a toast, never crash the activity. Default target is MediaStore
            // Pictures (scoped-storage-correct, no storage permission needed for our own insert;
            // mirrors the host's saveCurrentFrame). S0837 overwrite writes back to the source URI.
            val saved = try {
                val sourcePath = getCurrentFile()?.path.orEmpty()
                val merged = saveCompositor.compose(
                    source = DrawSaveCompositor.Source(manager.sessionId, overwriteUri?.toString() ?: sourcePath, base),
                    overlay = overlay,
                    imageOnOverlay = displayRect,
                    outputFormat = format.compressFormat,
                    metadata = withContext(Dispatchers.IO) { ImageMetadataReader.read(activity, sourcePath) },
                ).getOrThrow()
                // Overwriting now would replace the picture with the screen-sized one.
                if (overwriteUri != null && !merged.isFullResolution) {
                    Toast.makeText(activity, R.string.draw_save_full_size_unavailable, Toast.LENGTH_LONG).show()
                    manager.promptSaveAs { name -> save(overlay, name, close) }
                    return@launch
                }
                val bytes = merged.bytes
                val consentTarget = overwriteUri?.let { uri ->
                    resolveOverwriteConsentTarget(uri, sourceName, bytes, close)
                }
                if (consentTarget == OverwriteOutcome.CONSENT_REQUESTED) {
                    return@launch
                }
                when (consentTarget) {
                    OverwriteOutcome.WRITTEN -> true
                    OverwriteOutcome.FAILED -> false
                    null -> withContext(ioDispatcher) { insertIntoPictures(target, bytes) }
                    OverwriteOutcome.CONSENT_REQUESTED -> return@launch
                }
            } catch (e: Exception) {
                e.errorUnlessCancellation("Standalone draw save failed")
                false
            }
            Toast.makeText(
                activity,
                if (saved) R.string.draw_save_ok_toast else R.string.draw_overlay_save_failed,
                Toast.LENGTH_SHORT
            ).show()
            // A failed save keeps the editor and its strokes, so the user can try again.
            if (!saved) return@launch
            manager.exitDrawMode(save = false)
            saveCompositor.discardSource()
            if (close) activity.finish()
        }
    }

    private enum class OverwriteOutcome { WRITTEN, CONSENT_REQUESTED, FAILED }

    private suspend fun resolveOverwriteConsentTarget(
        overwriteUri: Uri,
        sourceName: String,
        bytes: ByteArray,
        close: Boolean,
    ): OverwriteOutcome = if (overwriteUri.scheme == ContentResolver.SCHEME_FILE) {
        overwriteLocalFile(overwriteUri, sourceName, bytes, close)
    } else {
        overwriteContentUri(overwriteUri, sourceName, bytes, close)
    }

    private suspend fun overwriteLocalFile(
        overwriteUri: Uri,
        sourceName: String,
        bytes: ByteArray,
        close: Boolean,
    ): OverwriteOutcome {
        val localPath = overwriteUri.path
        if (localPath == null) {
            return OverwriteOutcome.FAILED
        }
        val consentManager = (activity as? PlayerActionHost)?.imageWriteConsentManager
        val consentUri = withContext(ioDispatcher) {
            MediaStoreWriteConsent.findConsentUriIfNeeded(activity, localPath)
        }
        return if (consentUri != null && consentManager != null) {
            consentManager.requestWriteConsent(
                WriteConsentRequest(
                    kind = WriteConsentKind.STANDALONE_DRAW,
                    sourcePath = localPath,
                    sourceName = sourceName,
                    targetUri = consentUri,
                    bytes = bytes,
                    options = WriteConsentOptions(closeAfterSave = close),
                ),
            )
            OverwriteOutcome.CONSENT_REQUESTED
        } else {
            withContext(ioDispatcher) {
                InPlaceFileReplacer.replace(File(localPath), "draw") { out ->
                    out.write(bytes)
                    true
                }
                MediaStoreNotifier.notifyFile(activity.applicationContext, localPath, "modification")
                OverwriteOutcome.WRITTEN
            }
        }
    }

    private suspend fun overwriteContentUri(
        overwriteUri: Uri,
        sourceName: String,
        bytes: ByteArray,
        close: Boolean,
    ): OverwriteOutcome {
        val consentManager = (activity as? PlayerActionHost)?.imageWriteConsentManager
        return try {
            withContext(ioDispatcher) {
                // Keeps the original MediaStore entry, name and path.
                val backupDir = File(activity.filesDir, URI_BACKUP_DIR)
                ContentUriOverwriter.overwrite(activity.contentResolver, overwriteUri, bytes, backupDir)
                OverwriteOutcome.WRITTEN
            }
        } catch (e: SecurityException) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                MediaStoreWriteConsent.isMediaStoreUri(overwriteUri) &&
                consentManager != null
            ) {
                val sourcePath = getCurrentFile()?.path.orEmpty()
                consentManager.requestWriteConsent(
                    WriteConsentRequest(
                        kind = WriteConsentKind.STANDALONE_DRAW,
                        sourcePath = sourcePath,
                        sourceName = sourceName,
                        targetUri = overwriteUri,
                        bytes = bytes,
                        options = WriteConsentOptions(closeAfterSave = close),
                    ),
                )
                OverwriteOutcome.CONSENT_REQUESTED
            } else {
                e.errorUnlessCancellation("Standalone draw overwrite refused")
                OverwriteOutcome.FAILED
            }
        }
    }

    private fun newFileName(chosen: String?, sourceName: String): String {
        val extension = DrawImageFormat.targetFor(sourceName).format.extension
        val baseName = sourceName.substringBeforeLast('.').ifBlank { "drawing" }
        val name = chosen?.takeIf { it.isNotBlank() }
            ?: ImageEditorFileNamer.buildName(baseName, extension, ImageEditorFileNamer.DRAW)
        return ImageEditorFileNamer.ensureExtension(name, extension)
    }

    // MediaStore numbers a taken display name itself, so an insert never replaces an existing picture.
    private fun insertIntoPictures(target: DrawImageFormat.Target, bytes: ByteArray): Boolean {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, target.fileName)
            put(MediaStore.Images.Media.MIME_TYPE, target.format.mimeType)
            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES)
        }
        val resolver = activity.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return false
        var written = false
        try {
            resolver.openSyncedOutputStream(uri, "w")?.let { output ->
                output.use { it.write(bytes) }
                // Only after close(): the sync that proves the bytes landed runs there.
                written = true
            }
        } finally {
            // An empty row would show up in the gallery as a broken picture.
            if (!written) resolver.delete(uri, null, null)
        }
        return written
    }

    // S0679 - apply the draw-editor crop: compose the cropped working image and swap it in, keeping
    // the crop undoable (ADR-4).
    private fun applyCrop(
        compositor: DrawCropCompositor,
        normalizedRect: RectF,
        viewW: Int,
        viewH: Int,
    ) {
        val base = getDisplayedBitmap() ?: run {
            Toast.makeText(activity, R.string.draw_crop_failed, Toast.LENGTH_SHORT).show()
            return
        }
        val current = getCurrentFile() ?: run {
            Toast.makeText(activity, R.string.draw_crop_failed, Toast.LENGTH_SHORT).show()
            return
        }
        val overlay = manager.getOverlayBitmap()
        val displayRect = getImageDisplayRect()
        val selectionRect = RectF(
            normalizedRect.left * viewW,
            normalizedRect.top * viewH,
            normalizedRect.right * viewW,
            normalizedRect.bottom * viewH,
        )
        lifecycleScope.launch {
            val cropped = try {
                compositor.composeCroppedWorkingImage(
                    source = DrawSaveCompositor.Source(manager.sessionId, current.path, base),
                    overlayBitmap = overlay,
                    displayRect = displayRect,
                    selectionRect = selectionRect,
                )
            } catch (e: Exception) {
                e.errorUnlessCancellation("Standalone draw crop failed")
                withContext(Dispatchers.Main) {
                    Toast.makeText(activity, R.string.draw_crop_failed, Toast.LENGTH_SHORT).show()
                }
                return@launch
            } finally {
                // S0679: getOverlayBitmap() hands back a fresh throwaway snapshot; the compositor copies
                // only the region it needs and does not take ownership, so release it here to avoid
                // leaking one overlay-size bitmap per crop within a draw session.
                overlay?.recycle()
            }
            withContext(Dispatchers.Main) {
                setDisplayedBitmap(cropped)
                manager.beginCropUndo(
                    restoreBase = { setDisplayedBitmap(base) },
                    reapplyBase = { setDisplayedBitmap(cropped) },
                )
            }
        }
    }
}
