package com.sza.fastmediasorter.data.repository

import android.content.Context
import com.sza.fastmediasorter.core.util.PathUtils
import com.sza.fastmediasorter.data.cloud.CloudDownloadUseCase
import com.sza.fastmediasorter.data.network.FtpFileOperationHandler
import com.sza.fastmediasorter.data.network.SftpFileOperationHandler
import com.sza.fastmediasorter.data.network.SmbFileOperationHandler
import com.sza.fastmediasorter.data.transfer.trash.SafTrashManager
import com.sza.fastmediasorter.data.transfer.trash.TrashFolderContract
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.usecase.FileOperation
import com.sza.fastmediasorter.domain.usecase.FileOperationResult
import com.sza.fastmediasorter.util.image.SafImageDocumentTransport
import com.sza.fastmediasorter.utils.SafHelper
import dagger.Lazy
import dagger.hilt.android.qualifiers.ApplicationContext
import timber.log.Timber
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Handles staging remote (SMB/SFTP/FTP/Cloud) and SAF document files into local cache storage
 * and committing edited bytes back safely without overwriting on partial failures.
 */
@Singleton
internal class RemoteMetadataTransport @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val smbHandler: SmbFileOperationHandler,
    private val sftpHandler: SftpFileOperationHandler,
    private val ftpHandler: FtpFileOperationHandler,
    private val cloudDownload: Lazy<CloudDownloadUseCase>,
    private val safTrashManager: SafTrashManager,
) {
    private val safTransport = SafImageDocumentTransport(context)

    fun isNetworkPath(path: String): Boolean = PathUtils.isNetworkPath(path, includeCloud = false)

    fun isCloudPath(path: String): Boolean =
        path.startsWith("cloud://", ignoreCase = true) || path.startsWith("cloud:/", ignoreCase = true)

    fun isContentUri(path: String): Boolean = SafHelper.isContentUri(path)

    suspend fun downloadToTemp(mediaFile: MediaFile, stageDir: File): File? {
        if (!stageDir.exists()) stageDir.mkdirs()
        val path = mediaFile.path
        val fileName = if (isContentUri(path)) {
            safTransport.displayName(path)
        } else {
            mediaFile.name.ifBlank { path.substringAfterLast('/') }
        }
        val target = File(stageDir, fileName)
        if (target.exists() && !target.delete()) {
            Timber.w("RemoteMetadataTransport: could not delete stale %s", target.path)
        }
        return when {
            isContentUri(path) -> stageSaf(path, target)
            isCloudPath(path) -> downloadCloud(path, stageDir, fileName, target)
            isNetworkPath(path) -> downloadNetwork(path, stageDir, target)
            else -> null
        }
    }

    private fun stageSaf(path: String, target: File): File? = try {
        safTransport.stage(path, target)
        target
    } catch (e: IOException) {
        Timber.w(e, "RemoteMetadataTransport: SAF stage failed for %s", path)
        null
    } catch (e: SecurityException) {
        Timber.w(e, "RemoteMetadataTransport: SAF stage denied for %s", path)
        null
    }

    private suspend fun downloadCloud(
        path: String,
        stageDir: File,
        fileName: String,
        target: File,
    ): File? {
        val ok = cloudDownload.get().downloadToPublic(
            cloudPath = path,
            destPath = stageDir.absolutePath,
            fileName = fileName,
            overwrite = true,
        )
        return if (ok && target.exists()) target else null
    }

    private suspend fun downloadNetwork(path: String, stageDir: File, target: File): File? {
        val op = FileOperation.Copy(
            sources = listOf(networkHandle(path)),
            destination = stageDir,
            overwrite = true,
        )
        val result = executeCopy(path, op)
        return if (result is FileOperationResult.Success && target.exists()) target else null
    }

    suspend fun backupSafToTrash(documentPath: String, timestampMs: Long): Boolean {
        val res = safTrashManager.moveToTrash(documentPath, timestampMs)
        if (res.isFailure) {
            Timber.w(res.exceptionOrNull(), "RemoteMetadataTransport: SAF trash backup skipped")
        }
        return res.isSuccess
    }

    suspend fun overwriteSaf(documentPath: String, edited: File): Boolean = try {
        safTransport.overwrite(documentPath, edited)
        true
    } catch (e: IOException) {
        Timber.w(e, "RemoteMetadataTransport: SAF overwrite failed for %s", documentPath)
        false
    } catch (e: SecurityException) {
        Timber.w(e, "RemoteMetadataTransport: SAF overwrite denied for %s", documentPath)
        false
    }

    suspend fun placeCopyBesideSaf(documentPath: String, edited: File, copyName: String): String? = try {
        safTransport.placeBeside(documentPath, edited, copyName)
    } catch (e: IOException) {
        Timber.w(e, "RemoteMetadataTransport: SAF copy beside failed for %s", documentPath)
        null
    } catch (e: SecurityException) {
        Timber.w(e, "RemoteMetadataTransport: SAF copy beside denied for %s", documentPath)
        null
    }

    suspend fun backupNetworkToTrash(originalFile: File, sourcePath: String, timestampMs: Long): Boolean {
        val parentDir = sourcePath.substringBeforeLast('/', "")
        if (parentDir.isEmpty()) return false
        val snapshotDir = TrashFolderContract.buildSnapshotPath(parentDir, timestampMs)
        val op = FileOperation.Copy(
            sources = listOf(originalFile),
            destination = networkHandle(snapshotDir),
            overwrite = true,
        )
        val result = executeCopy(sourcePath, op)
        return result is FileOperationResult.Success && result.skippedCount == 0
    }

    suspend fun uploadToNetwork(editedFile: File, targetNetworkPath: String, overwrite: Boolean): Boolean {
        val destDir = targetNetworkPath.substringBeforeLast('/', "")
        if (destDir.isEmpty()) return false
        val op = FileOperation.Copy(
            sources = listOf(editedFile),
            destination = networkHandle(destDir),
            overwrite = overwrite,
        )
        val result = executeCopy(targetNetworkPath, op)
        return result is FileOperationResult.Success && result.skippedCount == 0
    }

    private suspend fun executeCopy(path: String, op: FileOperation.Copy): FileOperationResult? = when {
        path.startsWith("smb://", ignoreCase = true) -> smbHandler.executeCopy(op)
        path.startsWith("sftp://", ignoreCase = true) -> sftpHandler.executeCopy(op)
        path.startsWith("ftp://", ignoreCase = true) -> ftpHandler.executeCopy(op)
        else -> null
    }

    private fun networkHandle(remotePath: String): File = object : File(remotePath) {
        override fun getAbsolutePath(): String = remotePath
        override fun getPath(): String = remotePath
    }
}
