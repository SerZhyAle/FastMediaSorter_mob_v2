package com.sza.fastmediasorter.data.trim

import android.content.Context
import android.net.Uri
import com.sza.fastmediasorter.core.di.ApplicationScope
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.capture.LocalCaptureDestinationWriter
import com.sza.fastmediasorter.domain.model.ClipTrimDefaults
import com.sza.fastmediasorter.domain.trim.ClipSourceResolver
import com.sza.fastmediasorter.domain.trim.LocalResolvedFile
import com.sza.fastmediasorter.domain.usecase.DownloadCloudFileToCacheUseCase
import com.sza.fastmediasorter.domain.usecase.DownloadNetworkFileUseCase
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Resolves local, content://, network (SMB/SFTP/FTP), and cloud:// sources into readable local
 * files for Media3/MediaExtractor trimming, and persists finished local clips via
 * [LocalCaptureDestinationWriter].
 */
@Singleton
class ClipSourceResolverImpl @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val downloadNetworkFileUseCase: DownloadNetworkFileUseCase,
    private val downloadCloudFileToCacheUseCase: DownloadCloudFileToCacheUseCase,
    private val localCaptureDestinationWriter: LocalCaptureDestinationWriter,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    @param:ApplicationScope private val applicationScope: CoroutineScope,
) : ClipSourceResolver {

    override suspend fun resolveToLocalFile(
        sourcePath: String,
        displayName: String,
        fileSize: Long,
        onProgress: (Int) -> Unit,
    ): Result<LocalResolvedFile> = withContext(ioDispatcher) {
        try {
            when {
                sourcePath.startsWith("content://") -> stageContentUri(sourcePath, displayName, onProgress)
                isNetworkPath(sourcePath) -> stageNetworkFile(sourcePath, displayName, onProgress)
                sourcePath.startsWith("cloud://") || sourcePath.startsWith("cloud:/") ->
                    stageCloudFile(sourcePath, displayName, fileSize, onProgress)
                else -> resolvePlainLocalFile(sourcePath)
            }
        } catch (e: IOException) {
            e.rethrowIfCancellation()
            Timber.e(e, "ClipSourceResolver: IO failure resolving %s", sourcePath)
            Result.failure(e)
        } catch (e: SecurityException) {
            e.rethrowIfCancellation()
            Timber.e(e, "ClipSourceResolver: permission failure resolving %s", sourcePath)
            Result.failure(e)
        }
    }

    override fun createTempOutputFile(extension: String): File {
        val dir = File(context.cacheDir, TRIM_WORK_DIR).also { it.mkdirs() }
        val ext = extension.trimStart('.').ifEmpty { "mp4" }
        return File(dir, "trim_out_${UUID.randomUUID()}.$ext")
    }

    override suspend fun saveToLocalFolder(
        tempOutputFile: File,
        folderPath: String,
        fileName: String,
    ): Result<String> = withContext(ioDispatcher) {
        localCaptureDestinationWriter.writeCapture(tempOutputFile, folderPath, fileName)
            .map { it.displayName }
    }

    // ViewModel.onCleared calls this on the main thread, so the disk work leaves it.
    override fun cleanupTempFile(file: File?) {
        if (file == null) return
        applicationScope.launch(ioDispatcher) { deleteWorkFile(file) }
    }

    private fun deleteWorkFile(file: File) {
        val workDir = File(context.cacheDir, TRIM_WORK_DIR)
        val inWorkDir = file.parentFile?.absolutePath == workDir.absolutePath
        if (inWorkDir && file.exists() && !file.delete()) {
            Timber.w("ClipSourceResolver: failed to delete temp file %s", file.name)
        }
    }

    override fun resolveSameFolderPath(sourcePath: String): String? {
        if (sourcePath.isBlank() || sourcePath.startsWith("content://")) {
            return null
        }
        val normalized = sourcePath.trimEnd('/')
        val lastSlash = normalized.lastIndexOf('/')
        val schemeIdx = normalized.indexOf("://")
        return when {
            lastSlash <= 0 -> null
            schemeIdx >= 0 && lastSlash <= schemeIdx + SCHEME_SLASH_OFFSET -> null
            else -> normalized.substring(0, lastSlash)
        }
    }

    private fun resolvePlainLocalFile(sourcePath: String): Result<LocalResolvedFile> {
        val cleanPath = if (sourcePath.startsWith("file://")) {
            Uri.parse(sourcePath).path ?: sourcePath
        } else {
            sourcePath
        }
        val file = File(cleanPath)
        return if (file.exists() && file.canRead()) {
            Result.success(LocalResolvedFile(file, isTempCopy = false))
        } else {
            Result.failure(IOException("Source file unreadable: $cleanPath"))
        }
    }

    private fun stageContentUri(
        sourceUriString: String,
        displayName: String,
        onProgress: (Int) -> Unit,
    ): Result<LocalResolvedFile> {
        val uri = Uri.parse(sourceUriString)
        val ext = displayName.substringAfterLast('.', "mp4")
        val target = File(File(context.cacheDir, TRIM_WORK_DIR).also { it.mkdirs() }, "src_${UUID.randomUUID()}.$ext")
        val input = context.contentResolver.openInputStream(uri)
            ?: return Result.failure(IOException("Cannot open content URI"))
        input.use { stream ->
            FileOutputStream(target).use { out ->
                stream.copyTo(out)
            }
        }
        onProgress(ClipTrimDefaults.MAX_PROGRESS_PERCENT)
        return Result.success(LocalResolvedFile(target, isTempCopy = true))
    }

    private suspend fun stageNetworkFile(
        remotePath: String,
        displayName: String,
        onProgress: (Int) -> Unit,
    ): Result<LocalResolvedFile> {
        val ext = displayName.substringAfterLast('.', "mp4")
        val target = File(File(context.cacheDir, TRIM_WORK_DIR).also { it.mkdirs() }, "net_${UUID.randomUUID()}.$ext")
        val ok = downloadNetworkFileUseCase.execute(remotePath, target, onProgress)
        return if (ok && target.exists()) {
            Result.success(LocalResolvedFile(target, isTempCopy = true))
        } else {
            target.delete()
            Result.failure(IOException("Network download failed"))
        }
    }

    private suspend fun stageCloudFile(
        cloudPath: String,
        displayName: String,
        fileSize: Long,
        onProgress: (Int) -> Unit,
    ): Result<LocalResolvedFile> {
        onProgress(CLOUD_DOWNLOAD_START_PCT)
        val cached = downloadCloudFileToCacheUseCase.execute(cloudPath, fileSize, displayName)
        return if (cached != null && cached.exists()) {
            onProgress(ClipTrimDefaults.MAX_PROGRESS_PERCENT)
            // Cached inside UnifiedFileCache; keep cache entry intact (not a private trim temp copy).
            Result.success(LocalResolvedFile(cached, isTempCopy = false))
        } else {
            Result.failure(IOException("Cloud download failed"))
        }
    }

    private fun isNetworkPath(path: String): Boolean =
        path.startsWith("smb://") ||
            path.startsWith("smb:/") ||
            path.startsWith("sftp://") ||
            path.startsWith("sftp:/") ||
            path.startsWith("ftp://") ||
            path.startsWith("ftp:/")

    private companion object {
        const val TRIM_WORK_DIR = "clip_trim"
        const val SCHEME_SLASH_OFFSET = 2
        const val CLOUD_DOWNLOAD_START_PCT = 10
    }
}
