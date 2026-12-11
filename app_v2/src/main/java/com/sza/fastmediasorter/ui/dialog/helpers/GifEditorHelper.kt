package com.sza.fastmediasorter.ui.dialog.helpers

import android.content.Context
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.util.PathUtils
import com.sza.fastmediasorter.domain.usecase.DownloadNetworkFileUseCase
import com.sza.fastmediasorter.util.image.SafImageDocumentTransport
import com.sza.fastmediasorter.utils.SafHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.IOException

/**
 * Helper class for GIF editing operations
 * Handles network file downloads, document staging, cleanup, and messaging
 */
class GifEditorHelper(
    private val context: Context,
    private val downloadNetworkFileUseCase: DownloadNetworkFileUseCase
) {
    private var downloadedTempFile: File? = null
    private val documents = SafImageDocumentTransport(context)

    /**
     * Check if path is a network file (SMB/S/FTP/Cloud)
     */
    fun isNetworkPath(path: String): Boolean =
        PathUtils.isNetworkPath(path, includeCloud = true)

    /** True when the GIF use cases cannot open [path] as a file and work on a cache copy instead. */
    fun isStagedSource(path: String): Boolean = isNetworkPath(path) || SafHelper.isContentUri(path)

    /**
     * Prepare GIF file for editing
     * - For local files: returns original path
     * - For network files: downloads to temp cache and returns temp path
     * - For document-tree files (`content://`): copies to temp cache and returns temp path
     * - Caches the temp file to avoid fetching it again
     */
    suspend fun prepareGifFile(
        gifPath: String,
        onProgress: (String) -> Unit
    ): String? = withContext(Dispatchers.IO) {
        if (!isStagedSource(gifPath)) {
            return@withContext gifPath // Already local
        }

        // Check if already downloaded
        downloadedTempFile?.let {
            if (it.exists()) {
                Timber.d("GifEditorHelper: Using cached temp file: ${it.absolutePath}")
                return@withContext it.absolutePath
            }
        }
        
        // Update progress to show downloading
        withContext(Dispatchers.Main) {
            onProgress(context.getString(R.string.msg_gif_downloading))
        }

        // Download to temp cache. A document URI ends in an encoded id, so its name comes from the provider.
        val tempDir = context.cacheDir
        val isDocument = SafHelper.isContentUri(gifPath)
        val fileName = if (isDocument) {
            documents.displayName(gifPath)
        } else {
            gifPath.substringAfterLast('/').substringBefore('?')
        }
        val tempFile = File(tempDir, "gif_edit_${System.currentTimeMillis()}_$fileName")

        Timber.d("GifEditorHelper: Downloading source file to ${tempFile.absolutePath}")

        val success = if (isDocument) {
            stageDocument(gifPath, tempFile)
        } else {
            downloadNetworkFileUseCase.execute(remotePath = gifPath, targetFile = tempFile)
        }

        if (success) {
            downloadedTempFile = tempFile
            Timber.d("GifEditorHelper: Download successful")
            return@withContext tempFile.absolutePath
        } else {
            Timber.e("GifEditorHelper: Download failed")
            return@withContext null
        }
    }
    
    /**
     * Writes an in-place edit of the cache copy back into the document it came from; any other source
     * was already edited where it lives.
     * @return [editedPath], or the failure that left the document with its old bytes.
     */
    suspend fun writeBackIfDocument(gifPath: String, editedPath: String): Result<String> =
        withContext(Dispatchers.IO) {
            if (!SafHelper.isContentUri(gifPath)) return@withContext Result.success(editedPath)
            try {
                documents.overwrite(gifPath, File(editedPath))
                Result.success(editedPath)
            } catch (e: IOException) {
                Timber.e(e, "GifEditorHelper: could not write the edited GIF into $gifPath")
                Result.failure(e)
            } catch (e: SecurityException) {
                Timber.e(e, "GifEditorHelper: no write access to $gifPath")
                Result.failure(e)
            } finally {
                // The cache copy already holds the edit; a retry has to start from the document's own bytes.
                cleanup()
            }
        }

    private fun stageDocument(documentPath: String, target: File): Boolean = try {
        documents.stage(documentPath, target)
        true
    } catch (e: IOException) {
        Timber.e(e, "GifEditorHelper: could not read $documentPath")
        false
    } catch (e: SecurityException) {
        Timber.e(e, "GifEditorHelper: no read access to $documentPath")
        false
    }

    /**
     * Clean up downloaded temp file
     * Call this when dialog is dismissed or operation is complete
     */
    fun cleanup() {
        downloadedTempFile?.let { file ->
            if (file.exists()) {
                file.delete()
                Timber.d("GifEditorHelper: Cleaned up temp file: ${file.absolutePath}")
            }
        }
        downloadedTempFile = null
    }
    
    /**
     * Get success message for operation
     */
    fun getSuccessMessage(
        operation: GifOperation,
        isNetwork: Boolean,
        vararg args: Any
    ): String {
        return when (operation) {
            GifOperation.EXTRACT_FRAMES -> {
                val frameCount = args[0] as Int
                if (isNetwork) {
                    context.getString(R.string.msg_gif_network_extract_success, frameCount)
                } else {
                    context.getString(R.string.msg_gif_extract_success, frameCount)
                }
            }
            GifOperation.CHANGE_SPEED -> {
                val multiplier = args[0] as Float
                if (isNetwork) {
                    context.getString(R.string.msg_gif_network_speed_success, multiplier)
                } else {
                    context.getString(R.string.msg_gif_speed_success, multiplier)
                }
            }
            GifOperation.SAVE_FIRST_FRAME -> {
                if (isNetwork) {
                    context.getString(R.string.msg_gif_network_first_frame_success)
                } else {
                    context.getString(R.string.msg_gif_first_frame_success)
                }
            }
        }
    }
    
    /**
     * Get progress message for preparing file
     */
    fun getPreparingMessage(operation: GifOperation, isNetwork: Boolean): String {
        return if (isNetwork) {
            context.getString(R.string.msg_preparing_file)
        } else {
            when (operation) {
                GifOperation.EXTRACT_FRAMES -> context.getString(R.string.msg_gif_extracting)
                GifOperation.CHANGE_SPEED -> context.getString(R.string.msg_gif_changing_speed)
                GifOperation.SAVE_FIRST_FRAME -> context.getString(R.string.msg_gif_saving_first_frame)
            }
        }
    }
}

/**
 * GIF editing operations
 */
enum class GifOperation {
    EXTRACT_FRAMES,
    CHANGE_SPEED,
    SAVE_FIRST_FRAME
}
