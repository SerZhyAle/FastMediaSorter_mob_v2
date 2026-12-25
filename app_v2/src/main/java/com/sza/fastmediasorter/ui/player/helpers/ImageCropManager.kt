package com.sza.fastmediasorter.ui.player.helpers

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import android.graphics.RectF
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.LifecycleCoroutineScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.util.errorUnlessCancellation
import com.sza.fastmediasorter.domain.files.copyUnderFreeName
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.usecase.FileOperation
import com.sza.fastmediasorter.domain.usecase.FileOperationResult
import com.sza.fastmediasorter.domain.usecase.FileOperationUseCase
import com.sza.fastmediasorter.util.CaptureFileNamer
import com.sza.fastmediasorter.util.InPlaceFileReplacer
import com.sza.fastmediasorter.util.image.ImageMetadataReader
import com.sza.fastmediasorter.util.image.ImageMetadataWriter
import com.sza.fastmediasorter.util.image.ImageSavePlan
import com.sza.fastmediasorter.util.image.MediaStoreWriteConsent
import com.sza.fastmediasorter.util.image.SafImageDocumentTransport
import com.sza.fastmediasorter.util.image.UprightOrientation
import com.sza.fastmediasorter.util.image.imageEditFailureText
import com.sza.fastmediasorter.util.showBoundToHost
import com.sza.fastmediasorter.utils.SafHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import kotlin.math.roundToInt

/**
 * Self-contained engine for image crop and compress operations in the player.
 * Handles coordinate mapping with EXIF correction, region decode, file I/O, and
 * atomic overwrite for CROP, CROP_TO_FILE, and COMPRESS_COPY modes.
 *
 * No UI logic. Caller (PlayerActivity) manages the overlay view lifecycle.
 */
class ImageCropManager(
    private val context: Context,
    val lifecycleScope: LifecycleCoroutineScope,
    private val fileOperationUseCase: FileOperationUseCase
) {

    enum class CropMode { CROP, CROP_TO_FILE, COMPRESS_COPY }

    // S5334: a picker-added folder's file is a document URI, which no decoder or stream opens as a path.
    private val documents = SafImageDocumentTransport(context)

    interface Callback {
        fun onSuccess(savedPath: String, mode: CropMode)
        fun onError(message: String)
        fun onCropModeEntered(mode: CropMode)
        fun onCropModeExited()
        fun onWriteConsentRequired(
            consentUri: Uri,
            stagedFile: File,
            currentFile: MediaFile,
            currentResource: MediaResource?,
        ) {}
    }

    fun finishWriteConsentFlow() {
        clearCropEditMode()
    }

    private var currentMode: CropMode? = null
    private var activeCallback: Callback? = null
    var editModeCallback: ((com.sza.fastmediasorter.ui.player.state.PlayerImageEditMode) -> Unit)? = null

    // ── Entry / exit ────────────────────────────────────────────────────────

    fun enterCropMode(
        mode: CropMode,
        currentFile: MediaFile,
        currentResource: MediaResource?,
        callback: Callback
    ) {
        editModeCallback?.invoke(com.sza.fastmediasorter.ui.player.state.PlayerImageEditMode.CROP)
        currentMode = mode
        activeCallback = callback
        callback.onCropModeEntered(mode)
    }

    fun exitCropMode() {
        editModeCallback?.invoke(com.sza.fastmediasorter.ui.player.state.PlayerImageEditMode.NONE)
        currentMode = null
        activeCallback?.onCropModeExited()
        activeCallback = null
    }

    private fun clearCropEditMode() {
        if (currentMode != null) {
            currentMode = null
            activeCallback = null
            editModeCallback?.invoke(com.sza.fastmediasorter.ui.player.state.PlayerImageEditMode.NONE)
        }
    }

    // ── Coordinate mapping ──────────────────────────────────────────────────

    /**
     * Maps a normalised screen rectangle (0..1 relative to view) to pixel coordinates
     * in the original image space, applying EXIF orientation correction.
     *
     * @param screenRect  0..1 RectF relative to view dimensions.
     * @param viewWidth   View width in pixels.
     * @param viewHeight  View height in pixels.
     * @param filePath    Local file path.
     */
    suspend fun mapScreenRectToOriginal(
        screenRect: RectF,
        viewWidth: Int,
        viewHeight: Int,
        filePath: String
    ): Rect = withContext(Dispatchers.IO) {
        // Dimensions without decoding pixels
        val file = File(filePath.removePrefix("file://"))
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, opts)
        val origWidth = opts.outWidth.takeIf { it > 0 } ?: viewWidth
        val origHeight = opts.outHeight.takeIf { it > 0 } ?: viewHeight

        val stored = UprightOrientation.toStored(screenRect, UprightOrientation.matrixOf(file))
        Rect(
            (stored.left * origWidth).roundToInt().coerceIn(0, origWidth),
            (stored.top * origHeight).roundToInt().coerceIn(0, origHeight),
            (stored.right * origWidth).roundToInt().coerceIn(0, origWidth),
            (stored.bottom * origHeight).roundToInt().coerceIn(0, origHeight)
        )
    }

    // ── Crop (overwrite original) ───────────────────────────────────────────

    suspend fun performCrop(
        screenRect: RectF,
        viewWidth: Int,
        viewHeight: Int,
        currentFile: MediaFile,
        currentResource: MediaResource?,
        callback: Callback
    ) {
        val timestamp = System.currentTimeMillis()
        val ext = currentFile.name.substringAfterLast('.', "jpg")
        val outTemp = File(context.cacheDir, "crop_out_$timestamp.$ext")
        var srcTemp: File? = null
        var handedOffToConsent = false
        try {
            // ensureLocalSource must precede mapScreenRectToOriginal: BitmapFactory cannot decode
            // network URIs (SMB/SFTP/cloud), so origWidth/origHeight would fall back to viewWidth/
            // viewHeight and produce screen-space coords instead of image-pixel coords.
            val srcFile = ensureLocalSource(currentFile, currentResource, timestamp, ext)
                .also { srcTemp = if (it.path != currentFile.path.removePrefix("file://")) it else null }
            val mappedRect = mapScreenRectToOriginal(screenRect, viewWidth, viewHeight, srcFile.path)
            val normalizedSourcePath = currentFile.path.removePrefix("file://")
            var consentUri: Uri? = null

            val bitmap = withContext(Dispatchers.IO) {
                consentUri = if (SafHelper.isContentUri(normalizedSourcePath) || isNetworkUri(normalizedSourcePath)) {
                    null
                } else {
                    MediaStoreWriteConsent.findConsentUriIfNeeded(context, normalizedSourcePath)
                }
                // PlayerCropDelegate asks first; a network file shows its frames only after the download.
                ImageSavePlan.blockFor(srcFile.path) { consentUri != null }
                    ?.let { throw IOException("Cannot overwrite the source: $it") }
                // BitmapRegionDecoder returns raw (unrotated) pixels - rotate to match display orientation.
                val raw = decodeRegion(srcFile.path, mappedRect)
                UprightOrientation.apply(raw, UprightOrientation.matrixOf(srcFile))
            }

            withContext(Dispatchers.IO) {
                saveEdited(bitmap, srcFile, outTemp)
                if (consentUri == null) {
                    copyToDestination(outTemp, currentFile.path, currentResource)
                }
            }

            val resolvedConsentUri = consentUri
            if (resolvedConsentUri != null) {
                handedOffToConsent = true
                withContext(Dispatchers.Main) {
                    callback.onWriteConsentRequired(resolvedConsentUri, outTemp, currentFile, currentResource)
                }
            } else {
                withContext(Dispatchers.Main) {
                    clearCropEditMode()
                    callback.onSuccess(currentFile.path, CropMode.CROP)
                }
            }
        } catch (e: Exception) {
            e.errorUnlessCancellation("performCrop failed")
            withContext(Dispatchers.Main) {
                clearCropEditMode()
                callback.onError(e.imageEditFailureText(context, R.string.crop_failed))
            }
        } finally {
            if (!handedOffToConsent) {
                withContext(NonCancellable + Dispatchers.Main) { clearCropEditMode() }
            }
            withContext(Dispatchers.IO) {
                if (!handedOffToConsent) {
                    runCatching { outTemp.delete() }
                }
                srcTemp?.let { runCatching { it.delete() } }
            }
        }
    }

    // ── Crop to file (save fragment as new file) ────────────────────────────

    suspend fun performCropToFile(
        screenRect: RectF,
        viewWidth: Int,
        viewHeight: Int,
        currentFile: MediaFile,
        currentResource: MediaResource?,
        targetFileName: String,
        saveTo: MediaResource?,
        callback: Callback
    ) {
        val timestamp = System.currentTimeMillis()
        val ext = currentFile.name.substringAfterLast('.', "jpg")
        val writableName = ImageSavePlan.writableName(targetFileName)
        val outTemp = File(context.cacheDir, "crop_out_$timestamp.${writableName.substringAfterLast('.')}")
        var srcTemp: File? = null
        try {
            // ensureLocalSource must precede mapScreenRectToOriginal: BitmapFactory cannot decode
            // network URIs (SMB/SFTP/cloud), so origWidth/origHeight would fall back to viewWidth/
            // viewHeight and produce screen-space coords instead of image-pixel coords.
            val srcFile = ensureLocalSource(currentFile, currentResource, timestamp, ext)
                .also { srcTemp = if (it.path != currentFile.path.removePrefix("file://")) it else null }
            val mappedRect = mapScreenRectToOriginal(screenRect, viewWidth, viewHeight, srcFile.path)

            val bitmap = withContext(Dispatchers.IO) {
                // BitmapRegionDecoder returns raw (unrotated) pixels - rotate to match display orientation.
                val raw = decodeRegion(srcFile.path, mappedRect)
                UprightOrientation.apply(raw, UprightOrientation.matrixOf(srcFile))
            }

            val targetPath = withContext(Dispatchers.IO) {
                saveEdited(bitmap, srcFile, outTemp)
                writeCopy(outTemp, currentFile, saveTo, writableName)
            }

            withContext(Dispatchers.Main) {
                clearCropEditMode()
                callback.onSuccess(targetPath, CropMode.CROP_TO_FILE)
            }
        } catch (e: Exception) {
            e.errorUnlessCancellation("performCropToFile failed")
            withContext(Dispatchers.Main) {
                clearCropEditMode()
                callback.onError(context.getString(R.string.crop_to_file_failed))
            }
        } finally {
            withContext(NonCancellable + Dispatchers.Main) { clearCropEditMode() }
            withContext(Dispatchers.IO) {
                runCatching { outTemp.delete() }
                srcTemp?.let { runCatching { it.delete() } }
            }
        }
    }

    // ── Compressed copy ─────────────────────────────────────────────────────

    suspend fun performCompressedCopy(
        currentFile: MediaFile,
        currentResource: MediaResource?,
        targetFileName: String,
        saveTo: MediaResource?,
        callback: Callback
    ) {
        val timestamp = System.currentTimeMillis()
        val outTemp = File(context.cacheDir, "crop_out_$timestamp.jpg")
        var srcTemp: File? = null
        try {
            val srcFile = ensureLocalSource(
                currentFile,
                currentResource,
                timestamp,
                currentFile.name.substringAfterLast('.', "jpg")
            )
                .also { srcTemp = if (it.path != currentFile.path.removePrefix("file://")) it else null }

            val bitmap = withContext(Dispatchers.IO) {
                val rawOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(srcFile.path, rawOpts)
                val longSide = maxOf(rawOpts.outWidth, rawOpts.outHeight)
                val opts = BitmapFactory.Options().apply { inSampleSize = computeSampleSize(longSide, 1024) }
                val raw = BitmapFactory.decodeFile(srcFile.path, opts)
                    ?: throw IllegalStateException("Failed to decode source image")
                // BitmapFactory does not apply EXIF orientation - rotate to match display orientation.
                UprightOrientation.apply(raw, UprightOrientation.matrixOf(srcFile))
            }

            val targetPath = withContext(Dispatchers.IO) {
                saveEdited(bitmap, srcFile, outTemp, COMPRESSED_COPY_QUALITY)
                writeCopy(outTemp, currentFile, saveTo, jpegName(targetFileName))
            }

            withContext(Dispatchers.Main) { callback.onSuccess(targetPath, CropMode.COMPRESS_COPY) }
        } catch (e: Exception) {
            e.errorUnlessCancellation("performCompressedCopy failed")
            withContext(Dispatchers.Main) { callback.onError(context.getString(R.string.compress_copy_failed)) }
        } finally {
            withContext(Dispatchers.IO) {
                runCatching { outTemp.delete() }
                srcTemp?.let { runCatching { it.delete() } }
            }
        }
    }

    // ── Filename dialog ─────────────────────────────────────────────────────

    fun showCropFilenameDialog(
        activity: AppCompatActivity,
        mode: CropMode,
        sourceFile: MediaFile,
        isReadOnly: Boolean,
        destinationFolder: String,
        onConfirm: (String) -> Unit
    ) {
        val ext = ImageSavePlan.copyExtension(sourceFile.name)
        val baseName = sourceFile.name.substringBeforeLast('.')
        val defaultName = when (mode) {
            CropMode.COMPRESS_COPY -> ImageEditorFileNamer.buildName(baseName, "jpg", ImageEditorFileNamer.COMPRESS)
            CropMode.CROP_TO_FILE, CropMode.CROP ->
                ImageEditorFileNamer.buildName(baseName, ext, ImageEditorFileNamer.CROP)
        }

        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (16 * activity.resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
        }
        val message = TextView(activity).apply {
            text = activity.getString(R.string.crop_copy_dialog_message, SafHelper.formatDisplayPath(destinationFolder))
            val padBottom = (8 * activity.resources.displayMetrics.density).toInt()
            setPadding(0, 0, 0, padBottom)
        }
        container.addView(message)
        val editText = EditText(activity).apply {
            hint = activity.getString(R.string.dialog_crop_filename_hint)
            setText(defaultName)
            selectAll()
        }
        container.addView(editText)

        if (isReadOnly) {
            val note = TextView(activity).apply {
                text = activity.getString(R.string.crop_save_to_downloads_note)
                val padTop = (8 * activity.resources.displayMetrics.density).toInt()
                setPadding(0, padTop, 0, 0)
            }
            container.addView(note)
        }

        val titleRes = if (mode == CropMode.COMPRESS_COPY) R.string.menu_compress_copy else R.string.menu_crop_to_file
        MaterialAlertDialogBuilder(activity)
            .setTitle(titleRes)
            .setView(container)
            .setPositiveButton(R.string.ok) { _, _ ->
                val name = editText.text.toString().trim().ifEmpty { defaultName }
                onConfirm(name)
            }
            .setNegativeButton(R.string.cancel, null)
            .showBoundToHost(activity)
    }

    // ── Private helpers ─────────────────────────────────────────────────────

    /**
     * If the source is a network resource, download to a local temp file.
     * Returns a File pointing to a local copy (may be original local path).
     */
    private suspend fun ensureLocalSource(
        file: MediaFile,
        resource: MediaResource?,
        timestamp: Long,
        ext: String
    ): File = withContext(Dispatchers.IO) {
        if (SafHelper.isContentUri(file.path)) {
            val staged = File(context.cacheDir, "crop_src_$timestamp.$ext")
            documents.stage(file.path, staged)
            return@withContext staged
        }
        val localPath = file.path.removePrefix("file://")
        val isLocal = resource == null || resource.type.name == "LOCAL" ||
            file.path.startsWith("/") || file.path.startsWith("file://")
        if (isLocal) {
            return@withContext File(localPath)
        }
        // Network source: copy to cache.
        // FileOperation.Copy treats destination as a directory (joinPath appends source filename),
        // so we pass a real temp dir and rename the result to the expected single-file path.
        val tempDir = File(context.cacheDir, "crop_src_dir_$timestamp")
        tempDir.mkdirs()
        val result = fileOperationUseCase.execute(
            FileOperation.Copy(
                sources = listOf(File(file.path)),
                destination = tempDir,
                overwrite = true
            )
        )
        val tempDest = File(context.cacheDir, "crop_src_$timestamp.$ext")
        if (result is FileOperationResult.Success) {
            val copiedPath = (result as FileOperationResult.Success).copiedFilePaths.firstOrNull()
                ?: File(tempDir, file.name).absolutePath
            File(copiedPath).renameTo(tempDest)
            tempDir.deleteRecursively()
            if (!tempDest.exists()) throw IllegalStateException("Failed to place downloaded file: ${file.path}")
            tempDest
        } else {
            tempDir.deleteRecursively()
            throw IllegalStateException("Failed to download source file: ${file.path}")
        }
    }

    private fun decodeRegion(localPath: String, rect: Rect): Bitmap {
        val stream = FileInputStream(localPath)
        return stream.use { s ->
            @Suppress("DEPRECATION")
            val decoder = BitmapRegionDecoder.newInstance(s, false)
                ?: throw IllegalStateException("BitmapRegionDecoder failed for $localPath")
            val iw = decoder.width
            val ih = decoder.height
            // Re-clamp to actual decoder dimensions.
            // mapScreenRectToOriginal may have used wrong bounds (network-file fallback to view
            // dims, or EXIF-rotation producing negative coords that all clamp to the same edge).
            val safeLeft = rect.left.coerceIn(0, iw)
            val safeTop = rect.top.coerceIn(0, ih)
            val safeRight = rect.right.coerceIn(0, iw)
            val safeBottom = rect.bottom.coerceIn(0, ih)
            if (safeLeft >= safeRight || safeTop >= safeBottom) {
                decoder.recycle()
                // Log technical details before throwing - performCrop catches and logs the exception.
                Timber.w("crop rect collapsed to empty region after clamping: input=$rect image=${iw}x$ih")
                throw IllegalArgumentException(context.getString(R.string.crop_error_outside_image))
            }
            val safeRect = Rect(safeLeft, safeTop, safeRight, safeBottom)
            val bm = decoder.decodeRegion(safeRect, BitmapFactory.Options())
            decoder.recycle()
            bm ?: throw IllegalStateException("decodeRegion returned null")
        }
    }

    /** Encodes [bitmap] into [dest] as its extension names, with the metadata of [source], and recycles it. */
    private fun saveEdited(bitmap: Bitmap, source: File, dest: File, jpegQuality: Int = JPEG_QUALITY) {
        val format = when (dest.extension.lowercase()) {
            "png" -> Bitmap.CompressFormat.PNG
            "webp" -> losslessWebp()
            else -> Bitmap.CompressFormat.JPEG
        }
        val quality = if (format == Bitmap.CompressFormat.JPEG) jpegQuality else LOSSLESS_QUALITY
        val width = bitmap.width
        val height = bitmap.height
        val written = try {
            FileOutputStream(dest).use { out -> bitmap.compress(format, quality, out) }
        } finally {
            bitmap.recycle()
        }
        if (!written) throw IOException("Failed to encode ${dest.name}")
        ImageMetadataWriter.embedInto(dest, ImageMetadataReader.read(source), width, height)
    }

    private fun losslessWebp(): Bitmap.CompressFormat =
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            Bitmap.CompressFormat.WEBP_LOSSLESS
        } else {
            @Suppress("DEPRECATION")
            Bitmap.CompressFormat.WEBP
        }

    private fun jpegName(fileName: String): String =
        if (ImageSavePlan.copyExtension(fileName) == "jpg" && ImageSavePlan.isWritable(fileName)) {
            fileName
        } else {
            "${fileName.substringBeforeLast('.')}.jpg"
        }
    private suspend fun copyToDestination(
        sourceFile: File,
        destPath: String,
        destResource: MediaResource?
    ) = withContext(Dispatchers.IO) {
        // FileOperation.Copy treats `destination` as a directory and appends source.name,
        // so passing a full file path would cause Kotlin's copyTo to create a directory
        // at that path (EISDIR). For local destinations, write directly and notify MediaScanner.
        // Network detection follows FileOperationUseCase.isNetworkPath canonical forms -
        // `contains("://")` alone misses our canonical `smb:/host:port/share/..` (single slash).
        if (SafHelper.isContentUri(destPath)) {
            documents.overwrite(destPath, sourceFile)
            return@withContext
        }
        val isNetworkPath = isNetworkUri(destPath)
        if (!isNetworkPath) {
            val destFile = File(destPath)
            destFile.parentFile?.mkdirs()
            replaceAtomically(sourceFile, destFile)
            MediaScannerConnection.scanFile(context, arrayOf(destPath), null, null)
            return@withContext
        }

        // Network destination: FileOperation.Copy uses destination as a directory and appends
        // source.name - rename source to target filename first so the remote path is correct.
        val destFile = File(destPath)
        val destDir = destFile.parentFile ?: throw IllegalStateException("No parent dir for $destPath")
        val renamedSource = File(sourceFile.parent, destFile.name)
        sourceFile.renameTo(renamedSource)
        try {
            val result = fileOperationUseCase.execute(
                FileOperation.Copy(
                    sources = listOf(renamedSource),
                    destination = destDir,
                    overwrite = true
                )
            )
            if (result !is FileOperationResult.Success && result !is FileOperationResult.PartialSuccess) {
                throw IllegalStateException("Copy to destination failed: $destPath")
            }
        } finally {
            runCatching { renamedSource.delete() }
        }
    }

    /**
     * A document-tree resource takes the copy as a document beside the original (its root folder when the
     * provider cannot name that one); any other destination is written as a path.
     * @return the path or document URI actually written.
     */
    private suspend fun writeCopy(copy: File, source: MediaFile, saveTo: MediaResource?, name: String): String =
        if (saveTo != null && !saveTo.isReadOnly && SafHelper.isContentUri(saveTo.path)) {
            documents.placeBeside(source.path, copy, name, saveTo.path)
        } else {
            writeDerivedCopy(copy, resolveDestinationPath(saveTo, name, source.path))
        }

    /**
     * A derived copy (crop to file, compressed copy) never replaces a file already in the destination
     * (IMAGE-EDITOR rule 6): a taken name gets the next ordinal.
     * @return the path actually written.
     */
    private suspend fun writeDerivedCopy(sourceFile: File, destPath: String): String {
        if (isNetworkUri(destPath)) return uploadDerivedCopy(sourceFile, destPath)
        val requested = File(destPath)
        val directory = requireNotNull(requested.parentFile) { "No parent dir for $destPath" }
        directory.mkdirs()
        val target = File(directory, CaptureFileNamer.freeNameIn(directory, requested.name))
        replaceAtomically(sourceFile, target)
        MediaScannerConnection.scanFile(context, arrayOf(target.absolutePath), null, null)
        return target.absolutePath
    }

    private suspend fun uploadDerivedCopy(sourceFile: File, destPath: String): String {
        val directory = requireNotNull(File(destPath).parentFile) { "No parent dir for $destPath" }
        val copy = fileOperationUseCase.copyUnderFreeName(sourceFile, directory, destPath.substringAfterLast('/'))
        if (!copy.file.delete()) Timber.w("Failed to delete the uploaded temp copy ${copy.file.path}")
        check(copy.isCopied) { "Copy to destination failed: $destPath" }
        // Cut from the original string: File() collapses `scheme://`, and the caller reports this path.
        return "${destPath.substringBeforeLast('/')}/${copy.file.name}"
    }

    // copyTo truncates its target first, so a failure mid-copy would leave the user's original
    // truncated; delegate to InPlaceFileReplacer so public media folders (DCIM, Pictures) fall
    // back cleanly when FUSE refuses hidden .tmp siblings.
    private fun replaceAtomically(sourceFile: File, destFile: File) {
        InPlaceFileReplacer.replace(destFile, "crop") { out ->
            sourceFile.inputStream().use { input -> input.copyTo(out) }
            true
        }
    }

    private fun resolveDestinationPath(saveTo: MediaResource?, fileName: String, sourcePath: String): String {
        val folder = destinationFolder(saveTo, sourcePath)
        // Network URIs (smb:/, sftp://, etc.) must not pass through File() - its constructor
        // collapses `scheme://` to `scheme:/`, then absolutePath prepends `/`, producing
        // `/smb:/host/..` which downstream isNetworkPath checks fail to recognise canonically.
        if (isNetworkUri(folder)) return "${folder.trimEnd('/')}/$fileName"
        return File(folder, fileName).absolutePath
    }

    /**
     * The folder a derived copy of [sourcePath] is written to: beside the source, like the Image Edit
     * copies (`ImageSavePlan.copyTarget`), so one edit session leaves its outputs in one place. Downloads
     * when there is no writable resource; the resource root when the source's own folder cannot be used.
     */
    fun destinationFolder(saveTo: MediaResource?, sourcePath: String): String = when {
        // Virtual paths (virtual://...) have no real filesystem location - fall back to Downloads.
        saveTo == null || saveTo.isReadOnly || saveTo.path.startsWith("virtual://") ->
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).absolutePath
        // A document tree takes the copy beside the original (writeCopy); only the dialog reads this folder.
        SafHelper.isContentUri(saveTo.path) -> SafHelper.formatDisplayPath(sourcePath).substringBeforeLast('/')
        isNetworkUri(saveTo.path) ->
            sourcePath.takeIf(::isNetworkUri)?.substringBeforeLast('/') ?: saveTo.path.trimEnd('/')
        else -> (localSourceFolder(sourcePath) ?: File(saveTo.path)).absolutePath
    }

    private fun localSourceFolder(sourcePath: String): File? = sourcePath.removePrefix("file://")
        .takeIf { it.startsWith("/") }
        ?.let { File(it).parentFile }
        ?.takeIf { it.isDirectory && it.canWrite() }

    /**
     * Mirrors [com.sza.fastmediasorter.domain.usecase.FileOperationUseCase] isNetworkPath
     * shapes: `<proto>://`, `/<proto>://`, `/<proto>:/`, `<proto>:/`. Keep in sync.
     */
    private fun isNetworkUri(path: String): Boolean {
        val protocols = listOf("smb", "sftp", "ftp", "cloud")
        return protocols.any { proto ->
            path.startsWith("$proto://") ||
                path.startsWith("/$proto://") ||
                path.startsWith("/$proto:/") ||
                path.startsWith("$proto:/")
        }
    }

    private fun computeSampleSize(longSide: Int, maxSide: Int): Int {
        var sample = 1
        while (longSide / (sample * 2) > maxSide) sample *= 2
        return sample
    }

    private companion object {
        const val JPEG_QUALITY = 95
        const val LOSSLESS_QUALITY = 100
        const val COMPRESSED_COPY_QUALITY = 70
    }
}
