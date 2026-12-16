package com.sza.fastmediasorter.domain.usecase

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.sza.fastmediasorter.data.transfer.local.LocalDestinationCategory
import com.sza.fastmediasorter.data.transfer.local.MediaStoreLocalDestinationWriter
import com.sza.fastmediasorter.domain.files.copyUnderFreeName
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.model.SaveFallbackReason
import com.sza.fastmediasorter.domain.stats.CaptureKind
import com.sza.fastmediasorter.domain.stats.StatsEvent
import com.sza.fastmediasorter.domain.stats.StatsSink
import com.sza.fastmediasorter.util.CaptureFileNamer
import com.sza.fastmediasorter.util.PngTimeChunk
import com.sza.fastmediasorter.util.ScreenshotDestinationPolicy
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import javax.inject.Inject

class SaveScreenshotUseCase @Inject constructor(
    @ApplicationContext private val context: Context,
    private val fileOperationUseCase: FileOperationUseCase,
    private val mediaStoreLocalDestinationWriter: MediaStoreLocalDestinationWriter,
    // S0473: usage-statistics sink. Fire-and-forget; no-ops when collection is disabled.
    private val statsSink: StatsSink
) {

    sealed interface SaveResult {
        data class Success(
            val fileName: String,
            val destinationLabel: String,
            val savedUri: Uri?,
            val savedPath: String,
            // Non-null when the screenshot was redirected to a local folder because the selected
            // network resource was unreachable; the caller turns this into a user notification.
            val fallbackReason: SaveFallbackReason? = null
        ) : SaveResult

        data class Failure(val error: Throwable) : SaveResult
    }

    suspend operator fun invoke(
        bitmap: Bitmap,
        target: ScreenshotDestinationPolicy.Target
    ): SaveResult = withContext(Dispatchers.IO) {
        // CAPTURE-OUTPUT rule 16: the tIME chunk must hold the same second the name was formed from.
        val captureMillis = System.currentTimeMillis()
        val fileName = CaptureFileNamer.shared.allocate(
            CaptureFileNamer.CaptureKind.SCREENSHOT,
            ".png",
            timestampMillis = captureMillis,
        )
        val tempDir = File(context.cacheDir, TEMP_DIR_NAME)
        if (!tempDir.exists() && !tempDir.mkdirs()) {
            return@withContext SaveResult.Failure(
                IOException("Failed to create temp dir: ${tempDir.absolutePath}")
            )
        }
        val tempFile = File(tempDir, fileName)

        try {
            writeTempPng(bitmap, tempFile, captureMillis)
            val result = when (target) {
                is ScreenshotDestinationPolicy.Target.SelectedResource ->
                    saveToSelectedResource(tempFile, fileName, target.resource)
                is ScreenshotDestinationPolicy.Target.PublicCollection ->
                    saveToPublicCollection(tempFile, fileName, target)
            }
            // S0473: one gesture-captured screenshot saved.
            if (result is SaveResult.Success) statsSink.record(StatsEvent.Capture(CaptureKind.SCREENSHOT))
            result
        } catch (e: Exception) {
            SaveResult.Failure(e)
        } finally {
            if (!bitmap.isRecycled) {
                bitmap.recycle()
            }
            if (tempFile.exists()) {
                tempFile.delete()
            }
        }
    }

    private fun writeTempPng(bitmap: Bitmap, tempFile: File, captureMillis: Long) {
        FileOutputStream(tempFile).use { output ->
            PngTimeChunk.writePng(bitmap, captureMillis, output)
        }
    }

    private suspend fun saveToSelectedResource(
        tempFile: File,
        fileName: String,
        resource: MediaResource
    ): SaveResult {
        // CAPTURE-OUTPUT rules 5-6: a name the destination folder already holds is never replaced.
        val copy = fileOperationUseCase.copyUnderFreeName(tempFile, File(resource.path), fileName)
        // The copy renames its source to each attempted name, so the scratch file may have moved.
        copy.file.delete()
        return when (val result = copy.result) {
            is FileOperationResult.Success -> if (!copy.isCopied) {
                SaveResult.Failure(IOException("No free name in ${resource.name} for $fileName"))
            } else {
                SaveResult.Success(
                    fileName = copy.file.name,
                    destinationLabel = resource.name,
                    // Null when the destination path lies outside FileProvider scope (e.g. a network
                    // resource); post-capture actions then degrade to the silent save already done.
                    savedUri = runCatching {
                        FileProvider.getUriForFile(
                            context,
                            "${context.packageName}.fileprovider",
                            File(resource.path, copy.file.name)
                        )
                    }.getOrNull(),
                    savedPath = if (
                        resource.type == ResourceType.LOCAL &&
                        !resource.path.startsWith(CONTENT_URI_PREFIX)
                    ) {
                        File(resource.path, copy.file.name).absolutePath
                    } else {
                        "${resource.path.trimEnd('/')}/${copy.file.name}"
                    }
                )
            }
            is FileOperationResult.Failure ->
                SaveResult.Failure(IOException(result.error))
            is FileOperationResult.PartialSuccess ->
                SaveResult.Failure(IOException(result.errors.joinToString(separator = "; ")))
            is FileOperationResult.AuthenticationRequired ->
                SaveResult.Failure(SecurityException(result.message))
            is FileOperationResult.PermissionRequired ->
                SaveResult.Failure(SecurityException("Permission required for screenshot save"))
        }
    }

    private suspend fun saveToPublicCollection(
        tempFile: File,
        fileName: String,
        target: ScreenshotDestinationPolicy.Target.PublicCollection
    ): SaveResult {
        // CAPTURE-OUTPUT rules 5-6: pick a name free in the folder itself before the media store
        // gets a chance to append a suffix of its own.
        val folder = File(Environment.getExternalStorageDirectory(), target.relativePath.trim('/'))
        val finalName = CaptureFileNamer.freeNameIn(folder, fileName)
        val destination = LocalDestinationCategory.PublicCollection(
            collection = target.collection,
            relativePath = target.relativePath,
            displayName = finalName,
            mimeType = PNG_MIME_TYPE
        )
        val sink = mediaStoreLocalDestinationWriter
            .open(destination, overwrite = true)
            .getOrElse { return SaveResult.Failure(it) }

        try {
            FileInputStream(tempFile).use { input ->
                input.copyTo(sink.outputStream)
            }
        } catch (e: Exception) {
            sink.abort()
            return SaveResult.Failure(e)
        }

        return sink.commit()
            .fold(
                onSuccess = { committedUriString ->
                    val committedUri = Uri.parse(committedUriString)
                    val resolved = resolveCommittedPublicLocation(committedUri, folder, finalName)
                    SaveResult.Success(
                        fileName = resolved.fileName,
                        destinationLabel = publicFolderLabel(target.relativePath),
                        savedUri = committedUri,
                        savedPath = resolved.absolutePath,
                        fallbackReason = target.fallbackReason
                    )
                },
                onFailure = { SaveResult.Failure(it) }
            )
    }

    /**
     * Reads back the committed MediaStore display name and relative path on API 29+ so the
     * reported filesystem path matches the actual file even if MediaStore appended a collision
     * suffix; falls back to the pre-computed external-storage path on pre-Q or query failure.
     */
    private fun resolveCommittedPublicLocation(
        committedUri: Uri,
        fallbackFolder: File,
        fallbackName: String
    ): CommittedPublicLocation {
        val fallback = CommittedPublicLocation(
            fileName = fallbackName,
            absolutePath = File(fallbackFolder, fallbackName).absolutePath
        )
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || committedUri.scheme != CONTENT_SCHEME) {
            return fallback
        }
        val projection = arrayOf(
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.RELATIVE_PATH
        )
        val queried = runCatching {
            context.contentResolver.query(committedUri, projection, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val name = cursor.getString(0)?.takeIf { it.isNotBlank() } ?: return@use null
                val relPath = cursor.getString(1)?.trim('/')?.takeIf { it.isNotBlank() }
                    ?: return@use null
                CommittedPublicLocation(
                    fileName = name,
                    absolutePath = File(
                        File(Environment.getExternalStorageDirectory(), relPath),
                        name
                    ).absolutePath
                )
            }
        }.onFailure {
            Timber.w(it, "SaveScreenshotUseCase: committed path read-back failed for %s", committedUri)
        }.getOrNull()
        return queried ?: fallback
    }

    private fun publicFolderLabel(relativePath: String): String {
        val normalized = relativePath.trim('/')
        if (normalized.equals(Environment.DIRECTORY_DOWNLOADS, ignoreCase = true)) {
            return "Downloads"
        }
        return normalized.substringAfterLast('/').ifBlank { "Screenshots" }
    }

    private data class CommittedPublicLocation(
        val fileName: String,
        val absolutePath: String
    )

    companion object {
        private const val TEMP_DIR_NAME = "screenshot_capture"
        private const val PNG_MIME_TYPE = "image/png"
        private const val CONTENT_URI_PREFIX = "content://"
        private const val CONTENT_SCHEME = "content"
    }
}
