package com.sza.fastmediasorter.ui.player.helpers

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.RectF
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.text.Editable
import android.text.TextWatcher
import android.widget.EditText
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.util.errorUnlessCancellation
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.local.staging.LocalStagingRegistry
import com.sza.fastmediasorter.domain.files.FileNameConflictResolver
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.mutation.Mutation
import com.sza.fastmediasorter.domain.usecase.MergeDrawOverlayUseCase
import com.sza.fastmediasorter.ui.player.PlayerActivity
import com.sza.fastmediasorter.util.ContentUriOverwriter
import com.sza.fastmediasorter.util.InPlaceFileReplacer
import com.sza.fastmediasorter.util.deleteFilesConfirmText
import com.sza.fastmediasorter.util.deleteGoesToTrash
import com.sza.fastmediasorter.util.image.ImageMetadataReader
import com.sza.fastmediasorter.util.image.ImageSaveBlock
import com.sza.fastmediasorter.util.image.MediaStoreWriteConsent
import com.sza.fastmediasorter.util.queryIntentActivitiesCompat
import com.sza.fastmediasorter.util.showBoundTo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.util.UUID

enum class DrawSaveMode { SAVE, SAVE_AND_CLOSE, SAVE_AND_SHARE }

/**
 * Helper class that handles draw overlay actions and saving logic extracted from PlayerActivity.
 * Reduced PlayerActivity size by consolidating image drawing, merging, and file persistency routines.
 */
class PlayerDrawingSaveHelper(
    private val activity: PlayerActivity,
    private val mergeDrawOverlayUseCase: MergeDrawOverlayUseCase,
) {

    private companion object {
        const val TEMP_TAG = "draw"
        const val URI_BACKUP_DIR = "draw_backup"
    }

    private val saveDrawingUseCase by lazy {
        com.sza.fastmediasorter.domain.usecase.SaveDrawingUseCase(
            fileOperationUseCase = activity.playerHostFactory.fileOperation,
            stagingRegistry = activity.textNoteStagingRegistry,
            resourceRepository = activity.playerHostFactory.resourceRepository,
            statsSink = activity.statsSink,
        )
    }

    private val saveCompositor by lazy { DrawSaveCompositor(activity, mergeDrawOverlayUseCase) }

    // Set by an in-place save that keeps the editor open: the viewer still holds the picture from before it.
    private var viewerShowsOldPicture = false

    private val imageDrawOverlayManager get() = activity.imageDrawOverlayManager

    private val isDrawOverlayManagerReady: Boolean get() = activity.isDrawOverlayManagerReady

    fun syncDrawOverlayCurrentFile() {
        if (isDrawOverlayManagerReady) {
            imageDrawOverlayManager.currentFile = activity.viewModel.state.value.currentFile
            if (imageDrawOverlayManager.isDrawModeActive) {
                imageDrawOverlayManager.refreshSaveBlock()
            }
        }
    }

    private fun resolveSaveBlock(file: MediaFile): ImageSaveBlock? =
        DrawSaveReplaceability.blockFor(
            path = file.path,
            displayName = file.name,
            isResourceReadOnly = activity.viewModel.state.value.resource?.isReadOnly == true,
            isStagedNewDrawing = lookupStagedDrawing(file) != null,
            openContentHeader = { uri -> DrawSaveReplaceability.probeContentHeader(activity.contentResolver, uri) },
            canRequestWriteConsent = { path -> MediaStoreWriteConsent.findConsentUriIfNeeded(activity, path) != null },
        )

    fun setupDrawOverlayActionCallbacks() {
        imageDrawOverlayManager.setShareActionsVisible(hasImageShareTargets())
        imageDrawOverlayManager.saveBlockResolver = ::resolveSaveBlock
        imageDrawOverlayManager.actionCallback =
            object : ImageDrawOverlayManager.DrawOverlayActionCallback {
                override fun onSaveRequested(overlayBitmap: Bitmap) {
                    requestDrawSave(DrawSaveMode.SAVE, overlayBitmap)
                }

                override fun onSaveAndCloseRequested(overlayBitmap: Bitmap) {
                    requestDrawSave(DrawSaveMode.SAVE_AND_CLOSE, overlayBitmap)
                }

                override fun onSaveAndShareRequested(overlayBitmap: Bitmap) {
                    requestDrawSave(DrawSaveMode.SAVE_AND_SHARE, overlayBitmap)
                }

                override fun onShareRequested(overlayBitmap: Bitmap) {
                    shareCurrentDrawing(overlayBitmap)
                }

                override fun onCancelRequested() {
                    cancelDrawSession()
                }

                override fun onDeleteRequested() {
                    confirmAndDeleteCurrentFile()
                }

                override fun discardDeletesFile(): Boolean =
                    activity.viewModel.state.value.currentFile?.let { lookupStagedDrawing(it) } != null

                override fun isSessionFileShown(): Boolean = isStillOnSessionFile()
            }
    }

    /**
     * S0360: delete the file currently open in the drawing editor. Mandatory confirmation,
     * then delegate to the existing player delete (trash-aware), which returns to browse on
     * success and keeps the editor open with an error on failure.
     */
    private fun confirmAndDeleteCurrentFile() {
        val resource = activity.viewModel.state.value.resource
        if (resource?.isReadOnly == true) {
            Toast.makeText(activity, R.string.error_read_only, Toast.LENGTH_SHORT).show()
            return
        }
        val currentFile = activity.viewModel.state.value.currentFile
        if (currentFile == null) {
            Toast.makeText(activity, R.string.msg_no_file_to_delete, Toast.LENGTH_SHORT).show()
            return
        }
        if (!isStillOnSessionFile()) return
        if (activity.isFinishing || activity.isDestroyed) return
        val toTrash = deleteGoesToTrash(activity.viewModel.settings.value.useTrash, listOf(currentFile.path))
        MaterialAlertDialogBuilder(activity, R.style.ThemeOverlay_FastMediaSorter_MaterialAlertDialog_Destructive)
            .setTitle(R.string.confirm_delete_title)
            .setMessage(activity.resources.deleteFilesConfirmText(1, toTrash, currentFile.name))
            .setPositiveButton(R.string.delete) { _, _ ->
                activity.viewModel.deleteCurrentFileAndFinish()
            }
            .setNegativeButton(R.string.cancel, null)
            .showBoundTo(activity)
    }

    private fun requestDrawSave(mode: DrawSaveMode, overlayBitmap: Bitmap) {
        val currentFile = activity.viewModel.state.value.currentFile ?: run {
            Toast.makeText(activity, R.string.draw_save_failed_toast, Toast.LENGTH_SHORT).show()
            return
        }

        if (lookupStagedDrawing(currentFile) != null) {
            promptForDrawingName(currentFile.name) { chosenName ->
                commitStagedDrawing(mode, overlayBitmap, currentFile, chosenName)
            }
        } else {
            saveExistingDrawingInPlace(mode, overlayBitmap, currentFile)
        }
    }

    private fun commitStagedDrawing(
        mode: DrawSaveMode,
        overlayBitmap: Bitmap,
        currentFile: MediaFile,
        chosenName: String,
    ) {
        if (!currentFile.path.startsWith("/")) {
            Toast.makeText(activity, R.string.draw_save_failed_toast, Toast.LENGTH_SHORT).show()
            return
        }

        val target = targetForName(chosenName, currentFile.name)
        activity.lifecycleScope.launch {
            val bytes = buildMergedDrawing(overlayBitmap, target.format, isNewDrawing = true)?.bytes ?: return@launch
            val oldPath = currentFile.path
            val result = saveDrawingUseCase(
                currentLocalFile = File(oldPath),
                intendedName = target.fileName,
                imageBytes = bytes,
                keepEditableCopy = mode != DrawSaveMode.SAVE_AND_CLOSE,
            )

            val outcome = result.getOrElse { error ->
                Timber.e(error, "staged drawing save failed")
                withContext(Dispatchers.Main) {
                    Toast.makeText(activity, R.string.draw_save_failed_toast, Toast.LENGTH_SHORT).show()
                }
                return@launch
            }

            withContext(Dispatchers.Main) {
                outcome.editableLocalPath
                    ?.takeIf { it != oldPath }
                    ?.let { newPath ->
                        activity.viewModel.updateRenamedFilePath(oldPath, newPath)
                        // The session follows only its own file's new path, never whatever is shown now.
                        syncDrawOverlayCurrentFile()
                    }

                if (outcome.remoteFailureMessage != null) {
                    Toast.makeText(activity, R.string.draw_save_remote_failed, Toast.LENGTH_LONG).show()
                    return@withContext
                }

                activity.setResult(Activity.RESULT_OK)
                imageDrawOverlayManager.markCurrentStateSaved()
                Toast.makeText(activity, R.string.draw_save_ok_toast, Toast.LENGTH_SHORT).show()

                if (mode == DrawSaveMode.SAVE_AND_SHARE) {
                    shareDrawingBytes(bytes, outcome.finalName)
                }
                if (mode == DrawSaveMode.SAVE_AND_CLOSE) {
                    saveCompositor.discardSource()
                    activity.finish()
                }
            }
        }
    }

    private fun saveExistingDrawingInPlace(
        mode: DrawSaveMode,
        overlayBitmap: Bitmap,
        currentFile: MediaFile,
    ) {
        activity.lifecycleScope.launch {
            val block = withContext(activity.ioDispatcher) { resolveSaveBlock(currentFile) }
            if (block != null) {
                imageDrawOverlayManager.applySaveBlock(block)
                Toast.makeText(activity, block.reason, Toast.LENGTH_LONG).show()
                if (block != ImageSaveBlock.MISSING) {
                    imageDrawOverlayManager.promptSaveAs { name -> saveDrawingAs(overlayBitmap, name, mode) }
                }
                return@launch
            }
            val format = DrawImageFormat.of(currentFile.name) ?: return@launch
            val merged = buildMergedDrawing(overlayBitmap, format) ?: return@launch
            val path = currentFile.path
            val isOverwritable = path.startsWith("/") || path.startsWith("content://")
            // Overwriting now would replace the photo with the screen-sized picture.
            if (isOverwritable && !merged.isFullResolution) {
                Toast.makeText(activity, R.string.draw_save_full_size_unavailable, Toast.LENGTH_LONG).show()
                imageDrawOverlayManager.promptSaveAs { name -> saveDrawingAs(overlayBitmap, name, mode) }
                return@launch
            }
            val consentUri = withContext(activity.ioDispatcher) {
                MediaStoreWriteConsent.findConsentUriIfNeeded(activity, path)
            }
            if (consentUri != null) {
                requestDrawWriteConsent(consentUri, path, currentFile.name, merged, mode)
                return@launch
            }
            val writeOutcome = writeDrawingBytesInPlace(path, merged.bytes)

            withContext(Dispatchers.Main) {
                if (writeOutcome == DirectWriteOutcome.NEEDS_CONSENT) {
                    requestDrawWriteConsent(Uri.parse(path), path, currentFile.name, merged, mode)
                    return@withContext
                }
                if (writeOutcome != DirectWriteOutcome.WRITTEN) {
                    Toast.makeText(activity, R.string.draw_save_failed_toast, Toast.LENGTH_SHORT).show()
                    return@withContext
                }

                completeOverwriteUi(path, merged.bytes, merged.width, merged.height, currentFile.name, mode)
            }
        }
    }

    private fun requestDrawWriteConsent(
        targetUri: Uri,
        sourcePath: String,
        sourceName: String,
        merged: DrawSaveCompositor.MergedDrawing,
        mode: DrawSaveMode,
    ) {
        val isReadOnlyResource = activity.viewModel.state.value.resource?.isReadOnly == true
        activity.imageWriteConsentManager.requestWriteConsent(
            WriteConsentRequest(
                kind = WriteConsentKind.PLAYER_DRAW,
                sourcePath = sourcePath,
                sourceName = sourceName,
                targetUri = targetUri,
                bytes = merged.bytes,
                options = WriteConsentOptions(
                    drawMode = mode,
                    width = merged.width,
                    height = merged.height,
                    isReadOnlyResource = isReadOnlyResource,
                ),
            ),
        )
    }

    fun onWriteConsentOverwriteSucceeded(request: PendingWriteConsent, bytes: ByteArray) {
        completeOverwriteUi(
            path = request.sourcePath,
            bytes = bytes,
            width = request.width,
            height = request.height,
            sourceName = request.sourceName,
            mode = request.drawMode,
        )
    }

    fun onWriteConsentCopySaved(request: PendingWriteConsent, savedPath: String, bytes: ByteArray) {
        if (isDrawOverlayManagerReady && imageDrawOverlayManager.isDrawModeActive) {
            imageDrawOverlayManager.exitDrawMode(save = false)
        }
        saveCompositor.discardSource()
        val sameDirectory = savedPath.startsWith("/") &&
            !request.isReadOnlyResource &&
            savedPath.substringBeforeLast('/') == request.sourcePath.substringBeforeLast('/')
        if (sameDirectory) {
            announceNewDrawing(File(savedPath), bytes.size, besideSource = true)
        } else {
            activity.onFileSavedInFolder(savedPath)
        }
        if (request.drawMode == DrawSaveMode.SAVE_AND_SHARE) {
            activity.lifecycleScope.launch { shareDrawingBytes(bytes, savedPath.substringAfterLast('/')) }
        }
        if (request.drawMode == DrawSaveMode.SAVE_AND_CLOSE) {
            activity.finish()
        }
    }

    private fun completeOverwriteUi(
        path: String,
        bytes: ByteArray,
        width: Int,
        height: Int,
        sourceName: String,
        mode: DrawSaveMode,
    ) {
        activity.setResult(Activity.RESULT_OK)
        val drawActive = isDrawOverlayManagerReady && imageDrawOverlayManager.isDrawModeActive
        if (drawActive) {
            imageDrawOverlayManager.markCurrentStateSaved()
        }
        publishOverwrite(path, bytes.size, width, height)
        if (!drawActive) {
            viewerShowsOldPicture = false
            activity.viewModel.refreshCurrentFileInfo()
            activity.reloadCurrentImageInPlace()
        }
        Toast.makeText(activity, R.string.draw_save_ok_toast, Toast.LENGTH_SHORT).show()

        if (mode == DrawSaveMode.SAVE_AND_SHARE) {
            activity.lifecycleScope.launch { shareDrawingBytes(bytes, sourceName) }
        }
        if (mode == DrawSaveMode.SAVE_AND_CLOSE) {
            saveCompositor.discardSource()
            activity.finish()
        }
    }

    /** Tells Browse and MediaStore that the file under [path] now holds other bytes. */
    private fun publishOverwrite(path: String, sizeBytes: Int, width: Int, height: Int) {
        viewerShowsOldPicture = true
        if (path.startsWith("/")) {
            MediaScannerConnection.scanFile(activity.applicationContext, arrayOf(path), null, null)
        }
        val resourceId = activity.lifecycleManager.currentResourceId() ?: return
        val resourceType = activity.lifecycleManager.currentResourceType() ?: return
        activity.lifecycleManager.recordMutation(
            Mutation.Modify(
                resourceId = resourceId,
                canonicalPath = activity.lifecycleManager.pathNormalizer().canonical(path, resourceType),
                size = sizeBytes.toLong(),
                width = width,
                height = height,
                opId = UUID.randomUUID().toString(),
                timestampMs = System.currentTimeMillis(),
            ),
        )
    }

    private fun showSavedPictureIfStale() {
        if (!viewerShowsOldPicture) return
        viewerShowsOldPicture = false
        activity.viewModel.refreshCurrentFileInfo()
        activity.reloadCurrentImageInPlace()
    }

    private fun shareCurrentDrawing(overlayBitmap: Bitmap) {
        val currentFile = activity.viewModel.state.value.currentFile ?: run {
            Toast.makeText(activity, R.string.error_share_failed, Toast.LENGTH_SHORT).show()
            return
        }

        val target = DrawImageFormat.targetFor(currentFile.name)
        activity.lifecycleScope.launch {
            val bytes = buildMergedDrawing(overlayBitmap, target.format)?.bytes ?: return@launch
            withContext(Dispatchers.Main) {
                shareDrawingBytes(bytes, target.fileName)
            }
        }
    }

    // S0679 - wire the draw-editor crop tool to the compositor + working-image swap.
    fun setupDrawCropCallback() {
        val compositor = DrawCropCompositor(saveCompositor, mergeDrawOverlayUseCase)
        imageDrawOverlayManager.cropApplyCallback = { normalizedRect, viewW, viewH ->
            applyDrawCrop(compositor, normalizedRect, viewW, viewH)
        }
    }

    private fun applyDrawCrop(
        compositor: DrawCropCompositor,
        normalizedRect: RectF,
        viewW: Int,
        viewH: Int,
    ) {
        val baseBitmap = activity.viewModel.currentDisplayedBitmap ?: run {
            Toast.makeText(activity, R.string.draw_crop_failed, Toast.LENGTH_SHORT).show()
            return
        }
        val currentFile = activity.actionCurrentFile ?: run {
            Toast.makeText(activity, R.string.draw_crop_failed, Toast.LENGTH_SHORT).show()
            return
        }
        val overlay = imageDrawOverlayManager.getOverlayBitmap()
        val displayRect = activity.activityBinding.photoView.displayRect
            ?: RectF(0f, 0f, viewW.toFloat(), viewH.toFloat())
        // The overlay rect is normalised over the overlay view; lift it into canvas/selection coords.
        val selectionRect = RectF(
            normalizedRect.left * viewW,
            normalizedRect.top * viewH,
            normalizedRect.right * viewW,
            normalizedRect.bottom * viewH,
        )
        activity.lifecycleScope.launch {
            val cropped = try {
                compositor.composeCroppedWorkingImage(
                    source = DrawSaveCompositor.Source(imageDrawOverlayManager.sessionId, currentFile.path, baseBitmap),
                    overlayBitmap = overlay,
                    displayRect = displayRect,
                    selectionRect = selectionRect,
                )
            } catch (e: Exception) {
                e.errorUnlessCancellation("draw crop compose failed")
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
                showWorkingImage(cropped)
                imageDrawOverlayManager.beginCropUndo(
                    restoreBase = { showWorkingImage(baseBitmap) },
                    reapplyBase = { showWorkingImage(cropped) },
                )
            }
        }
    }

    private fun showWorkingImage(bitmap: Bitmap) {
        activity.activityBinding.photoView.setImageBitmap(bitmap)
        activity.viewModel.currentDisplayedBitmap = bitmap
    }

    // A name typed without an extension takes the source's one, as SaveDrawingUseCase would.
    private fun targetForName(name: String, sourceName: String): DrawImageFormat.Target {
        val sourceExtension = sourceName.substringAfterLast('.', "").ifBlank { DrawImageFormat.PNG.extension }
        return DrawImageFormat.targetFor(ImageEditorFileNamer.ensureExtension(name, sourceExtension))
    }

    /**
     * True while the player still shows the file the draw session holds. A session opened before the
     * file list loaded holds nothing yet, so the first file asked about becomes its file.
     */
    private fun isStillOnSessionFile(): Boolean {
        val shownPath = activity.viewModel.state.value.currentFile?.also {
            if (imageDrawOverlayManager.currentFile == null) imageDrawOverlayManager.currentFile = it
        }?.path
        val sessionPath = imageDrawOverlayManager.currentFile?.path
        val unchanged = shownPath != null && shownPath == sessionPath
        if (!unchanged) {
            Timber.w("draw session file changed: session=%s shown=%s", sessionPath, shownPath)
            Toast.makeText(activity, R.string.draw_save_file_changed, Toast.LENGTH_LONG).show()
        }
        return unchanged
    }

    // Every save, save-as and share composes through here, so none of them can put strokes on another file.
    private suspend fun buildMergedDrawing(
        overlayBitmap: Bitmap,
        format: DrawImageFormat,
        isNewDrawing: Boolean = false,
    ): DrawSaveCompositor.MergedDrawing? =
        if (isStillOnSessionFile()) mergeOntoSourceImage(overlayBitmap, format, isNewDrawing) else null

    private suspend fun mergeOntoSourceImage(
        overlayBitmap: Bitmap,
        format: DrawImageFormat,
        isNewDrawing: Boolean,
    ): DrawSaveCompositor.MergedDrawing? {
        val displayed = activity.viewModel.currentDisplayedBitmap ?: run {
            withContext(Dispatchers.Main) {
                Toast.makeText(activity, R.string.draw_save_failed_toast, Toast.LENGTH_SHORT).show()
            }
            return null
        }

        // S0679: PhotoView.getDisplayRect() returns null before the first layout / with no drawable set;
        // fall back to the full overlay bounds (no crop).
        val displayRect = activity.activityBinding.photoView.displayRect
            ?: RectF(0f, 0f, overlayBitmap.width.toFloat(), overlayBitmap.height.toFloat())
        val sourcePath = activity.viewModel.state.value.currentFile?.path.orEmpty()
        val metadata = withContext(activity.ioDispatcher) {
            val donor = ImageMetadataReader.read(activity, sourcePath)
            // CAPTURE-OUTPUT rule 16: a new drawing saved as a PNG dates itself in tIME.
            if (isNewDrawing) donor.withPngTimeFromExif() else donor
        }
        val mergeResult = saveCompositor.compose(
            source = DrawSaveCompositor.Source(imageDrawOverlayManager.sessionId, sourcePath, displayed),
            overlay = overlayBitmap,
            imageOnOverlay = displayRect,
            outputFormat = format.compressFormat,
            metadata = metadata,
        )
        return mergeResult.getOrElse { error ->
            Timber.e(error, "draw overlay merge failed")
            withContext(Dispatchers.Main) {
                Toast.makeText(activity, R.string.draw_save_failed_toast, Toast.LENGTH_SHORT).show()
            }
            null
        }
    }

    private enum class DirectWriteOutcome { WRITTEN, NEEDS_CONSENT, FAILED }

    private suspend fun writeDrawingBytesInPlace(path: String, bytes: ByteArray): DirectWriteOutcome {
        return withContext(activity.ioDispatcher) {
            try {
                when {
                    path.startsWith("content://") -> {
                        val backupDir = File(activity.filesDir, URI_BACKUP_DIR)
                        ContentUriOverwriter.overwrite(activity.contentResolver, Uri.parse(path), bytes, backupDir)
                        DirectWriteOutcome.WRITTEN
                    }

                    path.startsWith("/") -> {
                        writeDrawingFile(File(path), bytes)
                        DirectWriteOutcome.WRITTEN
                    }

                    else -> DirectWriteOutcome.FAILED
                }
            } catch (e: SecurityException) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                    path.startsWith("content://") &&
                    MediaStoreWriteConsent.isMediaStoreUri(Uri.parse(path))
                ) {
                    DirectWriteOutcome.NEEDS_CONSENT
                } else {
                    e.errorUnlessCancellation("draw in-place write refused for $path")
                    DirectWriteOutcome.FAILED
                }
            } catch (e: Throwable) {
                e.errorUnlessCancellation("draw in-place write failed for $path")
                DirectWriteOutcome.FAILED
            }
        }
    }

    private fun writeDrawingFile(target: File, bytes: ByteArray) {
        InPlaceFileReplacer.replace(target, TEMP_TAG) { out ->
            out.write(bytes)
            true
        }
    }

    fun cancelDrawSession() {
        val currentFile = activity.viewModel.state.value.currentFile
        val stagedDrawing = currentFile?.let(::lookupStagedDrawing)

        if (currentFile == null || stagedDrawing == null) {
            imageDrawOverlayManager.exitDrawMode(save = false)
            saveCompositor.discardSource()
            showSavedPictureIfStale()
            return
        }

        activity.lifecycleScope.launch {
            withContext(activity.ioDispatcher) {
                val localFile = File(currentFile.path)
                activity.textNoteStagingRegistry.unregister(localFile)
                if (localFile.exists() && !localFile.delete()) {
                    Timber.w("failed to delete staged drawing %s", localFile.absolutePath)
                }
                val sessionDir = localFile.parentFile
                if (sessionDir != null && sessionDir.name.startsWith("drawing_session_") && sessionDir.list().isNullOrEmpty()) {
                    sessionDir.delete()
                }
            }
            imageDrawOverlayManager.exitDrawMode(save = false)
            activity.finish()
        }
    }

    private fun lookupStagedDrawing(
        currentFile: MediaFile,
    ): LocalStagingRegistry.StagedEntry? {
        if (!currentFile.path.startsWith("/")) return null
        return activity.textNoteStagingRegistry.lookup(File(currentFile.path))
            ?.takeIf { it.kind == com.sza.fastmediasorter.data.local.staging.StagedKind.DRAWING }
    }

    private fun promptForDrawingName(defaultName: String, onConfirm: (String) -> Unit) {
        val forbiddenChars = setOf('/', '\\', ':', '*', '?', '"', '<', '>', '|')
        val input = EditText(activity).apply {
            setSingleLine(true)
            setText(defaultName)
            hint = activity.getString(R.string.draw_overlay_filename_hint)
        }

        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.text_editor_action_save)
            .setView(input)
            .setPositiveButton(R.string.ok) { _, _ ->
                onConfirm(input.text?.toString()?.trim().orEmpty())
            }
            .setNegativeButton(R.string.cancel, null)
            .create()

        dialog.showBoundTo(activity)

        val positiveButton = dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE)
        val validate = {
            val text = input.text?.toString()?.trim().orEmpty()
            positiveButton.isEnabled = text.isNotEmpty() && text.none { it in forbiddenChars }
        }
        validate()

        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = validate()
        })
        input.setSelection(input.text?.length ?: 0)
    }

    private fun hasImageShareTargets(): Boolean {
        val intent = Intent(Intent.ACTION_SEND).apply { type = "image/*" }
        return activity.packageManager.queryIntentActivitiesCompat(
            intent,
            android.content.pm.PackageManager.MATCH_DEFAULT_ONLY
        )
            .isNotEmpty()
    }

    /**
     * S0459: route the merged drawing through the unified «Send to..» menu instead of the system
     * chooser directly. The overlay→cache-file merge stays; only the destination fan-out is unified
     * (Keep-drawing, system Share, .. are registry receivers). Single applicable receiver launches
     * directly; multiple open the bottom sheet.
     */
    private suspend fun shareDrawingBytes(bytes: ByteArray, fileName: String) {
        val target = DrawImageFormat.targetFor(fileName.ifBlank { "drawing" })
        val shareFile = runCatching {
            withContext(activity.ioDispatcher) {
                val shareDir = File(activity.cacheDir, "draw_share").apply { mkdirs() }
                File(shareDir, target.fileName).apply {
                    writeBytes(bytes)
                }
            }
        }.getOrElse { error ->
            error.rethrowIfCancellation()
            Timber.e(error, "failed to prepare drawing share file")
            Toast.makeText(activity, R.string.error_share_failed, Toast.LENGTH_SHORT).show()
            return
        }

        val settings = activity.currentSettings ?: run {
            Toast.makeText(activity, R.string.error_share_failed, Toast.LENGTH_SHORT).show()
            return
        }
        val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", shareFile)
        val content = com.sza.fastmediasorter.core.share.ShareableContent(
            uris = listOf(uri),
            mime = target.format.mimeType,
            mediaType = MediaType.IMAGE,
            displayName = shareFile.name,
        )
        activity.sendToMenuManager.show(activity, content, settings)
    }

    /** Wires "Save as.." to [saveDrawingAs]. Called from PlayerManagerInitializer after bindToolbar(). */
    fun setupDrawOverlaySaveCallback() {
        imageDrawOverlayManager.saveCallback =
            object : ImageDrawOverlayManager.DrawOverlaySaveCallback {
                override fun onSaveRequested(overlayBitmap: Bitmap, filename: String) {
                    saveDrawingAs(overlayBitmap, filename, DrawSaveMode.SAVE)
                }
            }
    }

    /**
     * Merges and writes a NEW file under a free name beside the source (Downloads for a read-only or
     * remote source), then leaves draw mode for it. [mode] carries the close or share intent that led here.
     */
    private fun saveDrawingAs(overlayBitmap: Bitmap, filename: String, mode: DrawSaveMode) {
        val currentFile = activity.viewModel.state.value.currentFile ?: return
        val target = targetForName(filename, currentFile.name)
        val isReadOnly = activity.viewModel.state.value.resource?.isReadOnly ?: false
        val besideSource = !isReadOnly && currentFile.path.startsWith("/")

        activity.lifecycleScope.launch {
            val bytes = buildMergedDrawing(overlayBitmap, target.format)?.bytes ?: return@launch
            val sourcePath = currentFile.path.takeIf { besideSource }
            val written = writeNewDrawing(sourcePath, target.fileName, bytes) ?: run {
                Toast.makeText(activity, R.string.draw_overlay_save_failed, Toast.LENGTH_SHORT).show()
                return@launch
            }
            imageDrawOverlayManager.exitDrawMode(save = false)
            saveCompositor.discardSource()
            announceNewDrawing(written, bytes.size, besideSource)
            if (mode == DrawSaveMode.SAVE_AND_SHARE) shareDrawingBytes(bytes, written.name)
            if (mode == DrawSaveMode.SAVE_AND_CLOSE) activity.finish()
        }
    }

    private suspend fun writeNewDrawing(sourcePath: String?, fileName: String, bytes: ByteArray): File? =
        withContext(activity.ioDispatcher) {
            // A denied scoped-storage write, a full disk or a missing parent throws here; uncaught,
            // it escapes lifecycleScope.launch and kills the process.
            try {
                val directory = sourcePath?.let { File(it).parentFile }
                    ?: Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                val freeName = FileNameConflictResolver.resolveLocal(directory, fileName).first
                File(directory, freeName).also { writeDrawingFile(it, bytes) }
            } catch (e: Throwable) {
                e.errorUnlessCancellation("draw overlay save-as write failed for %s", fileName)
                null
            }
        }

    private fun announceNewDrawing(written: File, size: Int, besideSource: Boolean) {
        if (besideSource) {
            // Step 4.5: navigate to newly created file
            activity.viewModel.onFileCreatedInCurrentDirectory(
                MediaFile(
                    path = written.absolutePath,
                    name = written.name,
                    type = MediaType.IMAGE,
                    size = size.toLong(),
                    createdDate = System.currentTimeMillis(),
                ),
            )
        } else {
            Toast.makeText(
                activity,
                activity.getString(R.string.draw_overlay_saved_to_downloads, written.absolutePath),
                Toast.LENGTH_LONG,
            ).show()
        }
    }
}
