package com.sza.fastmediasorter.ui.player.helpers

import android.app.Activity
import android.content.IntentSender
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.os.bundleOf
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.util.CaptureFileNamer
import com.sza.fastmediasorter.util.ContentUriOverwriter
import com.sza.fastmediasorter.util.InPlaceFileReplacer
import com.sza.fastmediasorter.util.image.ImageSavePlan
import com.sza.fastmediasorter.util.image.MediaStoreWriteConsent
import com.sza.fastmediasorter.util.image.imageEditFailureText
import com.sza.fastmediasorter.util.showBoundToHost
import com.sza.fastmediasorter.utils.MediaStoreNotifier
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.util.UUID

enum class WriteConsentKind {
    PLAYER_DRAW,
    STANDALONE_DRAW,
    IMAGE_EDIT,
    CROP,
}

data class PendingWriteConsent(
    val kind: WriteConsentKind,
    val sourcePath: String,
    val sourceName: String,
    val targetUri: String,
    val stagedFilePath: String,
    val drawMode: DrawSaveMode = DrawSaveMode.SAVE,
    val closeAfterSave: Boolean = false,
    val width: Int = 0,
    val height: Int = 0,
    val isReadOnlyResource: Boolean = false,
    val pendingShareAfterCrop: Boolean = false,
)

data class WriteConsentOptions(
    val drawMode: DrawSaveMode = DrawSaveMode.SAVE,
    val closeAfterSave: Boolean = false,
    val width: Int = 0,
    val height: Int = 0,
    val isReadOnlyResource: Boolean = false,
    val pendingShareAfterCrop: Boolean = false,
)

class WriteConsentRequest(
    val kind: WriteConsentKind,
    val sourcePath: String,
    val sourceName: String,
    val targetUri: Uri,
    val bytes: ByteArray? = null,
    val stagedSourceFile: File? = null,
    val options: WriteConsentOptions = WriteConsentOptions(),
)

internal fun PendingWriteConsent.toBundle(): Bundle = bundleOf(
    KEY_KIND to kind.name,
    KEY_SOURCE_PATH to sourcePath,
    KEY_SOURCE_NAME to sourceName,
    KEY_TARGET_URI to targetUri,
    KEY_STAGED_FILE_PATH to stagedFilePath,
    KEY_DRAW_MODE to drawMode.name,
    KEY_CLOSE_AFTER_SAVE to closeAfterSave,
    KEY_WIDTH to width,
    KEY_HEIGHT to height,
    KEY_IS_READ_ONLY_RESOURCE to isReadOnlyResource,
    KEY_PENDING_SHARE_AFTER_CROP to pendingShareAfterCrop,
)

internal fun Bundle.toPendingWriteConsent(): PendingWriteConsent? {
    val kind = WriteConsentKind.entries.firstOrNull { it.name == getString(KEY_KIND) }
    val sourcePath = getString(KEY_SOURCE_PATH)
    val sourceName = getString(KEY_SOURCE_NAME)
    val targetUri = getString(KEY_TARGET_URI)
    val stagedFilePath = getString(KEY_STAGED_FILE_PATH)
    val drawMode = DrawSaveMode.entries.firstOrNull { it.name == getString(KEY_DRAW_MODE) } ?: DrawSaveMode.SAVE
    return when {
        kind == null -> null
        sourcePath == null || sourceName == null -> null
        targetUri == null || stagedFilePath == null -> null
        else -> PendingWriteConsent(
            kind = kind,
            sourcePath = sourcePath,
            sourceName = sourceName,
            targetUri = targetUri,
            stagedFilePath = stagedFilePath,
            drawMode = drawMode,
            closeAfterSave = getBoolean(KEY_CLOSE_AFTER_SAVE, false),
            width = getInt(KEY_WIDTH, 0),
            height = getInt(KEY_HEIGHT, 0),
            isReadOnlyResource = getBoolean(KEY_IS_READ_ONLY_RESOURCE, false),
            pendingShareAfterCrop = getBoolean(KEY_PENDING_SHARE_AFTER_CROP, false),
        )
    }
}

/**
 * Coordinates Android 11+ MediaStore write-consent requests for image edits, keeping staged output
 * and pending metadata across Activity recreation and process death.
 */
class ImageWriteConsentManager(
    private val activity: ComponentActivity,
    private val ioDispatcherProvider: () -> CoroutineDispatcher,
    private val callback: Callback,
) {
    interface Callback {
        fun onOverwriteSucceeded(request: PendingWriteConsent, bytes: ByteArray)
        fun onCopySaved(request: PendingWriteConsent, savedPath: String, bytes: ByteArray)
        fun onCancelled(request: PendingWriteConsent)
    }

    private var pending: PendingWriteConsent? = null
    private var restoreConsumed = false

    private val launcher = activity.registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult(),
    ) { result ->
        val current = takePending() ?: return@registerForActivityResult
        handleConsentResult(current, result.resultCode == Activity.RESULT_OK)
    }

    init {
        activity.savedStateRegistry.registerSavedStateProvider(STATE_KEY) {
            pending?.toBundle() ?: Bundle()
        }
    }

    fun hasPendingConsent(): Boolean = pending != null

    fun requestWriteConsent(request: WriteConsentRequest) {
        activity.lifecycleScope.launch {
            val stagedFile = withContext(ioDispatcherProvider()) { stageOutput(request) } ?: run {
                Toast.makeText(activity, failureToastFor(request.kind), Toast.LENGTH_LONG).show()
                callback.onCancelled(
                    PendingWriteConsent(
                        kind = request.kind,
                        sourcePath = request.sourcePath,
                        sourceName = request.sourceName,
                        targetUri = request.targetUri.toString(),
                        stagedFilePath = "",
                        drawMode = request.options.drawMode,
                        closeAfterSave = request.options.closeAfterSave,
                        width = request.options.width,
                        height = request.options.height,
                        isReadOnlyResource = request.options.isReadOnlyResource,
                        pendingShareAfterCrop = request.options.pendingShareAfterCrop,
                    ),
                )
                return@launch
            }

            val pendingConsent = PendingWriteConsent(
                kind = request.kind,
                sourcePath = request.sourcePath,
                sourceName = request.sourceName,
                targetUri = request.targetUri.toString(),
                stagedFilePath = stagedFile.absolutePath,
                drawMode = request.options.drawMode,
                closeAfterSave = request.options.closeAfterSave,
                width = request.options.width,
                height = request.options.height,
                isReadOnlyResource = request.options.isReadOnlyResource,
                pendingShareAfterCrop = request.options.pendingShareAfterCrop,
            )

            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                showSaveCopyDialog(pendingConsent, stagedFile)
                return@launch
            }

            restoreConsumed = true
            pending = pendingConsent
            try {
                val pendingIntent = MediaStoreWriteConsent.createWriteRequest(
                    activity.contentResolver,
                    request.targetUri,
                )
                launcher.launch(IntentSenderRequest.Builder(pendingIntent.intentSender).build())
            } catch (e: SecurityException) {
                Timber.e(e, "ImageWriteConsentManager: createWriteRequest refused for %s", request.targetUri)
                pending = null
                showSaveCopyDialog(pendingConsent, stagedFile)
            } catch (e: IntentSender.SendIntentException) {
                Timber.e(e, "ImageWriteConsentManager: failed to launch consent for %s", request.targetUri)
                pending = null
                showSaveCopyDialog(pendingConsent, stagedFile)
            } catch (e: IllegalArgumentException) {
                Timber.e(e, "ImageWriteConsentManager: invalid consent target %s", request.targetUri)
                pending = null
                showSaveCopyDialog(pendingConsent, stagedFile)
            }
        }
    }

    private fun takePending(): PendingWriteConsent? {
        if (!restoreConsumed && activity.savedStateRegistry.isRestored) {
            restoreConsumed = true
            pending = activity.savedStateRegistry.consumeRestoredStateForKey(STATE_KEY)?.toPendingWriteConsent()
        }
        return pending.also { pending = null }
    }

    private fun handleConsentResult(request: PendingWriteConsent, granted: Boolean) {
        val stagedFile = File(request.stagedFilePath)
        if (!granted) {
            showSaveCopyDialog(request, stagedFile)
            return
        }
        activity.lifecycleScope.launch {
            var keepStagedForCopy = false
            val overwriteResult = withContext(ioDispatcherProvider()) {
                try {
                    if (!stagedFile.exists()) {
                        throw IOException("Staged output is missing: ${stagedFile.path}")
                    }
                    val bytes = stagedFile.readBytes()
                    ContentUriOverwriter.overwrite(
                        activity.contentResolver,
                        Uri.parse(request.targetUri),
                        bytes,
                        File(activity.filesDir, BACKUP_DIR),
                    )
                    MediaStoreNotifier.notifyFile(activity.applicationContext, request.sourcePath, "modification")
                    Result.success(bytes)
                } catch (e: SecurityException) {
                    keepStagedForCopy = true
                    Timber.e(e, "ImageWriteConsentManager: overwrite refused after grant for %s", request.targetUri)
                    Result.failure(e)
                } catch (e: IOException) {
                    Timber.e(e, "ImageWriteConsentManager: overwrite failed for %s", request.targetUri)
                    Result.failure(e)
                } finally {
                    if (!keepStagedForCopy) deleteQuietly(stagedFile)
                }
            }

            overwriteResult.fold(
                onSuccess = { bytes -> callback.onOverwriteSucceeded(request, bytes) },
                onFailure = { error ->
                    if (error is SecurityException) {
                        showSaveCopyDialog(request, stagedFile)
                    } else {
                        val message = error.imageEditFailureText(activity, failureToastFor(request.kind))
                        Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
                        callback.onCancelled(request)
                    }
                },
            )
        }
    }

    private fun showSaveCopyDialog(request: PendingWriteConsent, stagedFile: File) {
        if (activity.isFinishing || activity.isDestroyed) {
            deleteQuietly(stagedFile)
            callback.onCancelled(request)
            return
        }
        var handled = false
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.image_write_consent_denied_title)
            .setMessage(R.string.image_write_consent_denied_message)
            .setPositiveButton(R.string.image_write_consent_save_copy) { _, _ ->
                handled = true
                saveStagedAsCopy(request, stagedFile)
            }
            .setNegativeButton(R.string.cancel) { _, _ ->
                handled = true
                deleteQuietly(stagedFile)
                callback.onCancelled(request)
            }
            .setOnCancelListener {
                if (!handled) {
                    handled = true
                    deleteQuietly(stagedFile)
                    callback.onCancelled(request)
                }
            }
            .create()
        dialog.showBoundToHost(activity) ?: run {
            deleteQuietly(stagedFile)
            callback.onCancelled(request)
        }
    }

    private fun saveStagedAsCopy(request: PendingWriteConsent, stagedFile: File) {
        activity.lifecycleScope.launch {
            val copyResult = withContext(ioDispatcherProvider()) {
                try {
                    if (!stagedFile.exists()) {
                        throw IOException("Staged output is missing: ${stagedFile.path}")
                    }
                    val bytes = stagedFile.readBytes()
                    val copyName = buildCopyName(request)
                    val savedPath = writeCopy(request, copyName, bytes)
                        ?: throw IOException("Failed to create copy $copyName")
                    Result.success(savedPath to bytes)
                } catch (e: IOException) {
                    Timber.e(e, "ImageWriteConsentManager: copy fallback failed for %s", request.sourcePath)
                    Result.failure(e)
                } catch (e: SecurityException) {
                    Timber.e(e, "ImageWriteConsentManager: copy fallback refused for %s", request.sourcePath)
                    Result.failure(e)
                } finally {
                    deleteQuietly(stagedFile)
                }
            }

            copyResult.fold(
                onSuccess = { (savedPath, bytes) -> callback.onCopySaved(request, savedPath, bytes) },
                onFailure = { error ->
                    val message = error.imageEditFailureText(activity, failureToastFor(request.kind))
                    Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
                    callback.onCancelled(request)
                },
            )
        }
    }

    private fun writeCopy(request: PendingWriteConsent, copyName: String, bytes: ByteArray): String? {
        val mimeType = mimeTypeFor(copyName)
        if (request.kind == WriteConsentKind.STANDALONE_DRAW) {
            return MediaStoreWriteConsent.insertImageCopyIntoPictures(
                activity.contentResolver,
                copyName,
                mimeType,
                bytes,
            )
        }
        val target = if (!request.isReadOnlyResource && request.sourcePath.startsWith("/")) {
            ImageSavePlan.copyTarget(File(request.sourcePath), copyName)
        } else {
            val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            File(downloads, CaptureFileNamer.freeNameIn(downloads, copyName))
        }
        return try {
            target.parentFile?.mkdirs()
            InPlaceFileReplacer.replace(target, COPY_TEMP_TAG) { out ->
                out.write(bytes)
                true
            }
            MediaStoreNotifier.notifyFile(activity.applicationContext, target.absolutePath, "creation")
            target.absolutePath
        } catch (e: IOException) {
            Timber.w(e, "ImageWriteConsentManager: direct copy write failed, falling back to MediaStore")
            MediaStoreWriteConsent.insertImageCopyIntoPictures(
                activity.contentResolver,
                copyName,
                mimeType,
                bytes,
            )
        } catch (e: SecurityException) {
            Timber.w(e, "ImageWriteConsentManager: direct copy write refused, falling back to MediaStore")
            MediaStoreWriteConsent.insertImageCopyIntoPictures(
                activity.contentResolver,
                copyName,
                mimeType,
                bytes,
            )
        }
    }

    private fun stageOutput(request: WriteConsentRequest): File? {
        val stagingDir = File(activity.cacheDir, STAGING_DIR).apply { mkdirs() }
        pruneStaleStages(stagingDir)
        val ext = ImageSavePlan.copyExtension(request.sourceName)
        val stagedFile = File(stagingDir, "${UUID.randomUUID()}.$ext")
        return try {
            when {
                request.bytes != null -> {
                    stagedFile.writeBytes(request.bytes)
                    stagedFile
                }
                request.stagedSourceFile != null -> {
                    val source = request.stagedSourceFile
                    if (!source.exists()) return null
                    source.inputStream().use { input ->
                        stagedFile.outputStream().use { output -> input.copyTo(output) }
                    }
                    deleteQuietly(source)
                    stagedFile
                }
                else -> null
            }
        } catch (e: IOException) {
            Timber.e(e, "ImageWriteConsentManager: failed to stage output for %s", request.sourcePath)
            deleteQuietly(stagedFile)
            request.stagedSourceFile?.let(::deleteQuietly)
            null
        }
    }

    private fun pruneStaleStages(dir: File) {
        val cutoffMs = System.currentTimeMillis() - STALE_STAGE_MAX_AGE_MS
        dir.listFiles()?.forEach { file ->
            if (file.isFile && file.lastModified() < cutoffMs) {
                deleteQuietly(file)
            }
        }
    }

    private fun buildCopyName(request: PendingWriteConsent): String {
        val baseName = request.sourceName.substringBeforeLast('.').ifBlank { FALLBACK_BASE_NAME }
        val ext = ImageSavePlan.copyExtension(request.sourceName)
        val operation = when (request.kind) {
            WriteConsentKind.PLAYER_DRAW, WriteConsentKind.STANDALONE_DRAW -> ImageEditorFileNamer.DRAW
            WriteConsentKind.IMAGE_EDIT -> ImageEditorFileNamer.EDIT
            WriteConsentKind.CROP -> ImageEditorFileNamer.CROP
        }
        return ImageEditorFileNamer.buildName(baseName, ext, operation)
    }

    private fun mimeTypeFor(fileName: String): String = when (fileName.substringAfterLast('.', "").lowercase()) {
        "png" -> "image/png"
        "webp" -> "image/webp"
        else -> "image/jpeg"
    }

    private fun failureToastFor(kind: WriteConsentKind): Int = when (kind) {
        WriteConsentKind.PLAYER_DRAW -> R.string.draw_save_failed_toast
        WriteConsentKind.STANDALONE_DRAW -> R.string.draw_overlay_save_failed
        WriteConsentKind.IMAGE_EDIT -> R.string.toast_image_edits_failed
        WriteConsentKind.CROP -> R.string.crop_failed
    }

    private fun deleteQuietly(file: File) {
        if (file.exists() && !file.delete()) {
            Timber.w("ImageWriteConsentManager: failed to delete %s", file.path)
        }
    }

    private companion object {
        const val STATE_KEY = "image_write_consent"
        const val STAGING_DIR = "write_consent_stage"
        const val BACKUP_DIR = "write_consent_backup"
        const val COPY_TEMP_TAG = "copy"
        const val FALLBACK_BASE_NAME = "image"
        const val STALE_STAGE_MAX_AGE_MS = 24L * 60L * 60L * 1000L
    }
}

private const val KEY_KIND = "kind"
private const val KEY_SOURCE_PATH = "source_path"
private const val KEY_SOURCE_NAME = "source_name"
private const val KEY_TARGET_URI = "target_uri"
private const val KEY_STAGED_FILE_PATH = "staged_file_path"
private const val KEY_DRAW_MODE = "draw_mode"
private const val KEY_CLOSE_AFTER_SAVE = "close_after_save"
private const val KEY_WIDTH = "width"
private const val KEY_HEIGHT = "height"
private const val KEY_IS_READ_ONLY_RESOURCE = "is_read_only_resource"
private const val KEY_PENDING_SHARE_AFTER_CROP = "pending_share_after_crop"
