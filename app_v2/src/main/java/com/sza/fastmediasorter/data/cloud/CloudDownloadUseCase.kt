package com.sza.fastmediasorter.data.cloud

import android.content.Context
import com.sza.fastmediasorter.data.network.ConnectionThrottleManager
import com.sza.fastmediasorter.data.network.SmbClient
import com.sza.fastmediasorter.data.network.model.SmbResult
import com.sza.fastmediasorter.data.remote.ftp.FtpClient
import com.sza.fastmediasorter.data.remote.sftp.SftpClient
import com.sza.fastmediasorter.data.transfer.FileExistsException
import com.sza.fastmediasorter.data.transfer.adaptCloudProgress
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.usecase.ByteProgressCallback
import com.sza.fastmediasorter.domain.usecase.copyIntoSafTree
import com.sza.fastmediasorter.utils.MediaStoreNotifier
import com.sza.fastmediasorter.utils.SafHelper
import com.sza.fastmediasorter.utils.SmbPathUtils
import dagger.hilt.android.qualifiers.ApplicationContext
import timber.log.Timber
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Cloud -> any download primitive, extracted from `CloudFileOperationHandler` (S0494): the handler was
 * already above its size cap and the share-materialization path needs this trio without the copy/move
 * machinery that surrounds it there.
 *
 * Destinations may be local, SAF, smb://, sftp:// or ftp://; cloud->cloud belongs to `CloudToCloudTransferHelper`.
 */
@Singleton
class CloudDownloadUseCase @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val smbClient: SmbClient,
    private val sftpClient: SftpClient,
    private val ftpClient: FtpClient,
    private val cloudPathParser: CloudPathParser,
    private val networkCredentialsResolver: NetworkCredentialsResolver,
    private val cloudAuthHelper: CloudAuthenticationHelper
) {

    private val pathUtils = CloudFileOperationPathUtils(cloudPathParser)

    private fun getResourceType(path: String): ResourceType = pathUtils.getResourceType(path)

    private fun normalizeNetworkPath(path: String): String = pathUtils.normalizeNetworkPath(path)

    private fun extractSftpRemotePath(
        path: String,
        credentials: NetworkCredentialsResolver.NetworkCredentials
    ): String = pathUtils.extractSftpRemotePath(path, credentials)

    private fun extractFtpRemotePath(
        path: String,
        credentials: NetworkCredentialsResolver.NetworkCredentials
    ): String = pathUtils.extractFtpRemotePath(path, credentials)

    /**
     * S0266: single public entry point. Callers that hide the operation from the universal progress
     * dialog pass no callback.
     */
    suspend fun downloadToPublic(
        cloudPath: String,
        destPath: String,
        fileName: String,
        progressCallback: ByteProgressCallback? = null
    ): Boolean = downloadToPublic(
        cloudPath = cloudPath,
        destPath = destPath,
        fileName = fileName,
        overwrite = false,
        progressCallback = progressCallback
    )

    /**
     * Universal cloud->any download with explicit [overwrite] policy (defaults to false).
     */
    suspend fun downloadToPublic(
        cloudPath: String,
        destPath: String,
        fileName: String,
        overwrite: Boolean,
        progressCallback: ByteProgressCallback? = null
    ): Boolean = downloadToDestination(
        cloudPath = cloudPath,
        destPath = destPath,
        fileName = fileName,
        overwrite = overwrite,
        progressCallback = progressCallback
    ).isSuccess

    /** Returns the written path or document URI; a SAF conflict carries the existing document URI. */
    internal suspend fun downloadToDestination(
        cloudPath: String,
        destPath: String,
        fileName: String,
        overwrite: Boolean,
        progressCallback: ByteProgressCallback? = null
    ): Result<String> {
        val normalizedDestPath = normalizeNetworkPath(destPath)
        val treeUri = normalizedDestPath.takeIf { it.startsWith("content:/") }
            ?.let(SafHelper::normalizeContentUri)
        Timber.d("downloadFromCloudTo: $cloudPath -> $normalizedDestPath (orig: $destPath)")
        // S0266: build a scope bound to the current suspend context so the cloud progress adapter
        // can launch onProgress emissions concurrently with the download stream.
        val downloadScope = kotlinx.coroutines.CoroutineScope(kotlin.coroutines.coroutineContext)
        val cloudProgressEmitter = adaptCloudProgress(progressCallback, downloadScope)

        val pathInfo = cloudPathParser.parseCloudPath(cloudPath)
        val resolvedFileName = pathInfo?.let { resolveDisplayName(it, fileName) }
        val conflict = resolvedFileName != null &&
            !overwrite &&
            treeUri == null &&
            getResourceType(normalizedDestPath) == ResourceType.LOCAL &&
            File(normalizedDestPath, resolvedFileName).exists()

        // resolvedFileName is null exactly when pathInfo is; naming both lets the last branch use them unchecked.
        return if (pathInfo == null || resolvedFileName == null) {
            Timber.e("downloadFromCloudTo: Failed to parse cloud path: $cloudPath")
            Result.failure(IOException("Invalid cloud source"))
        } else if (conflict) {
            Timber.w(
                "downloadFromCloudTo: local destination exists and overwrite=false: %s/%s",
                normalizedDestPath,
                resolvedFileName
            )
            Result.failure(IOException("Local destination already exists"))
        } else if (treeUri != null) {
            downloadToSafTree(pathInfo, treeUri, resolvedFileName, overwrite, cloudProgressEmitter)
        } else {
            withDownloadedFile(pathInfo, cloudProgressEmitter) { tempFile ->
                val written = writeTempFileToDestination(
                    tempFile = tempFile,
                    normalizedDestPath = normalizedDestPath,
                    resolvedFileName = resolvedFileName,
                    overwrite = overwrite,
                    progressCallback = progressCallback
                )
                if (written) {
                    // This path format is used by existing filesystem and network operation callers.
                    Result.success("${destPath.removeSuffix("/")}/$fileName")
                } else {
                    Result.failure(IOException("Could not write cloud download"))
                }
            }
        }
    }

    private suspend fun downloadToSafTree(
        pathInfo: CloudPathParser.CloudPathInfo,
        treeUri: String,
        fileName: String,
        overwrite: Boolean,
        cloudProgressEmitter: ((TransferProgress) -> Unit)?
    ): Result<String> {
        return try {
            val existing = SafHelper.findChildInTree(context, treeUri, fileName)
            if (existing != null && !overwrite) {
                return Result.failure(FileExistsException(fileName, existing.uri.toString()))
            }

            withDownloadedFile(pathInfo, cloudProgressEmitter) { tempFile ->
                val target = copyIntoSafTree(context, tempFile.inputStream(), treeUri, fileName, overwrite, null)
                Result.success(target.uri.toString())
            }
        } catch (e: FileExistsException) {
            Result.failure(e)
        } catch (e: IOException) {
            Timber.w(e, "Cloud download could not write to SAF destination")
            Result.failure(e)
        } catch (e: SecurityException) {
            Timber.w(e, "Cloud download lost access to SAF destination")
            Result.failure(e)
        }
    }

    private suspend fun withDownloadedFile(
        pathInfo: CloudPathParser.CloudPathInfo,
        cloudProgressEmitter: ((TransferProgress) -> Unit)?,
        write: suspend (File) -> Result<String>
    ): Result<String> {
        val tempFile = File.createTempFile("cloud_download_", ".tmp", context.cacheDir)
        return try {
            if (downloadToTempFile(pathInfo, tempFile, cloudProgressEmitter)) {
                write(tempFile)
            } else {
                Result.failure(IOException("Cloud download failed"))
            }
        } finally {
            tempFile.delete()
        }
    }

    /**
     * S0266: defensive metadata fetch. If the caller passed a bare fileId (no extension, fits the
     * cloud-id charset), look up the real display-name from the provider so the final file lands with
     * the correct name and MIME-derivable extension.
     */
    private suspend fun resolveDisplayName(
        pathInfo: CloudPathParser.CloudPathInfo,
        fileName: String
    ): String {
        val bareIdPattern = Regex("^[A-Za-z0-9_-]{20,}$")
        if (!bareIdPattern.matches(fileName)) return fileName

        val metadataResult = cloudAuthHelper.executeWithAutoReauth(pathInfo) { client ->
            client.getFileMetadata(pathInfo.fileId)
        }
        return when (metadataResult) {
            is CloudResult.Success -> metadataResult.data.name.takeIf { it.isNotBlank() } ?: fileName
            else -> fileName
        }
    }

    /** Streams the cloud object into [tempFile]; false means the download itself failed. */
    private suspend fun downloadToTempFile(
        pathInfo: CloudPathParser.CloudPathInfo,
        tempFile: File,
        cloudProgressEmitter: ((TransferProgress) -> Unit)?
    ): Boolean {
        val downloadResult = cloudAuthHelper.executeWithAutoReauth(pathInfo) { client ->
            val resourceKey = "cloud://" + CloudLocations.authorityOf(pathInfo.provider.name, pathInfo.accountKey)
            val bufferSize = ConnectionThrottleManager.getRecommendedBufferSize(resourceKey)

            // Use BufferedOutputStream for performance
            java.io.BufferedOutputStream(tempFile.outputStream(), bufferSize).use { outputStream ->
                client.downloadFile(pathInfo.fileId, outputStream, cloudProgressEmitter)
            }
        }

        return if (downloadResult is CloudResult.Success) {
            true
        } else {
            val errorMsg = (downloadResult as? CloudResult.Error)?.message ?: "Re-authentication failed"
            Timber.e("downloadFromCloudTo: Download failed - $errorMsg")
            false
        }
    }

    /** Determine destination type and write. */
    private suspend fun writeTempFileToDestination(
        tempFile: File,
        normalizedDestPath: String,
        resolvedFileName: String,
        overwrite: Boolean,
        progressCallback: ByteProgressCallback?
    ): Boolean {
        val destType = getResourceType(normalizedDestPath)
        return when (destType) {
            ResourceType.LOCAL -> moveToLocal(tempFile, normalizedDestPath, resolvedFileName, overwrite)
            ResourceType.SMB -> uploadToSmb(tempFile, normalizedDestPath, resolvedFileName, progressCallback)
            ResourceType.SFTP -> uploadToSftp(tempFile, normalizedDestPath, resolvedFileName)
            ResourceType.FTP -> uploadToFtp(tempFile, normalizedDestPath, resolvedFileName, progressCallback)
            ResourceType.CLOUD -> {
                Timber.e("downloadFromCloudTo: Cannot download cloud to cloud, use copyCloudToCloud")
                false
            }
            ResourceType.WEAR_WATCH -> {
                // S1861: a cloud file reaches the watch by landing on the phone first and then going
                // over the transfer queue, so there is no cloud -> watch destination to write to here.
                Timber.e("downloadFromCloudTo: the watch is not a download destination, transfer it instead")
                false
            }
            ResourceType.HTTP_STREAM, ResourceType.RTSP_STREAM ->
                throw IllegalArgumentException("Cannot download to an internet stream destination: $destType")
        }
    }

    /** Move temp file to local destination, respecting [overwrite]. */
    private fun moveToLocal(
        tempFile: File,
        destDir: String,
        resolvedFileName: String,
        overwrite: Boolean
    ): Boolean {
        val localFile = File(destDir, resolvedFileName)
        val blockedByConflict = localFile.exists() && !overwrite
        val moved = if (!tempFile.exists()) {
            Timber.w("downloadFromCloudTo: downloaded temp copy vanished before cloud->local transfer")
            false
        } else if (blockedByConflict) {
            Timber.w("downloadFromCloudTo: refusing silent overwrite of ${localFile.absolutePath}")
            false
        } else {
            localFile.parentFile?.mkdirs()
            if (localFile.exists()) localFile.delete()
            moveOrCopy(tempFile, localFile, overwrite)
        }
        if (moved) {
            Timber.i("downloadFromCloudTo: SUCCESS - wrote to local ${localFile.absolutePath}")
            MediaStoreNotifier.notifyFile(context, localFile.absolutePath, "cloud-download")
        }
        return moved
    }

    /**
     * Move (rename) instead of copy so only one full copy ever exists on the volume: copying held the
     * temp and the destination simultaneously, doubling the peak footprint and filling the cache
     * volume when large cloud APKs are classified. renameTo is atomic and same-volume only; fall back
     * to copy across volumes.
     */
    private fun moveOrCopy(tempFile: File, localFile: File, overwrite: Boolean): Boolean {
        if (tempFile.renameTo(localFile)) return true
        return try {
            tempFile.copyTo(localFile, overwrite = overwrite)
            true
        } catch (e: java.io.IOException) {
            Timber.w(e, "downloadFromCloudTo: cloud->local transfer failed")
            // Drop any partially written destination so a truncated file is not
            // left behind or later mistaken for a valid copy.
            localFile.delete()
            false
        }
    }

    /**
     * The two guards every network destination shares: the downloaded temp copy must still exist, and
     * the destination must resolve to stored credentials. [kind] only names the protocol in the logs.
     */
    private suspend fun resolveUploadCredentials(
        tempFile: File,
        normalizedDestPath: String,
        kind: String
    ): NetworkCredentialsResolver.NetworkCredentials? =
        if (!tempFile.exists()) {
            Timber.w("downloadFromCloudTo: downloaded temp copy vanished before cloud->$kind transfer")
            null
        } else {
            networkCredentialsResolver.getCredentials(normalizedDestPath).also { credentials ->
                if (credentials == null) {
                    Timber.e("downloadFromCloudTo: No credentials for $kind path $normalizedDestPath")
                }
            }
        }

    /** Upload to SMB. */
    private suspend fun uploadToSmb(
        tempFile: File,
        normalizedDestPath: String,
        resolvedFileName: String,
        progressCallback: ByteProgressCallback?
    ): Boolean {
        val credentials = resolveUploadCredentials(tempFile, normalizedDestPath, "SMB")
        // Parsed, not cut by prefix: the path may spell a port, which the credentials row does not.
        val parsedPath = SmbPathUtils.parseSmbPath(normalizedDestPath)
        if (credentials == null || parsedPath == null) {
            return false
        }
        val remotePath = parsedPath.remotePath.trim('/')
        val remoteFilePath = if (remotePath.isEmpty()) resolvedFileName else "$remotePath/$resolvedFileName"

        val uploadResult = try {
            smbClient.uploadFile(
                networkCredentialsResolver.run { credentials.toSmbConnectionInfo() },
                remoteFilePath,
                tempFile.inputStream(),
                tempFile.length(),
                progressCallback
            )
        } catch (e: java.io.IOException) {
            Timber.w(e, "downloadFromCloudTo: cloud->SMB transfer failed")
            null
        }

        return when (uploadResult) {
            null -> false
            is SmbResult.Success -> {
                Timber.i("downloadFromCloudTo: SUCCESS - uploaded to SMB $remoteFilePath")
                true
            }
            is SmbResult.Error -> {
                Timber.e("downloadFromCloudTo: SMB upload failed - ${uploadResult.message}")
                false
            }
        }
    }

    /** Upload to SFTP. */
    private suspend fun uploadToSftp(
        tempFile: File,
        normalizedDestPath: String,
        resolvedFileName: String
    ): Boolean {
        val credentials = resolveUploadCredentials(tempFile, normalizedDestPath, "SFTP") ?: return false
        val remotePath = extractSftpRemotePath(normalizedDestPath, credentials)
        val remoteFilePath = if (remotePath.isEmpty() || remotePath == "/") {
            resolvedFileName
        } else {
            "$remotePath/$resolvedFileName"
        }

        val uploadResult = try {
            sftpClient.uploadFile(
                networkCredentialsResolver.run { credentials.toSftpConnectionInfo() },
                remoteFilePath,
                tempFile.inputStream(),
                tempFile.length()
            )
        } catch (e: java.io.IOException) {
            Timber.w(e, "downloadFromCloudTo: cloud->SFTP transfer failed")
            null
        }

        return uploadResult?.fold(
            onSuccess = {
                Timber.i("downloadFromCloudTo: SUCCESS - uploaded to SFTP $remoteFilePath")
                true
            },
            onFailure = { e ->
                Timber.e("downloadFromCloudTo: SFTP upload failed - ${e.message}")
                false
            }
        ) ?: false
    }

    /** Upload to FTP. A failed connect leaves nothing to disconnect, so only a live session is closed. */
    private suspend fun uploadToFtp(
        tempFile: File,
        normalizedDestPath: String,
        resolvedFileName: String,
        progressCallback: ByteProgressCallback?
    ): Boolean {
        val credentials = resolveUploadCredentials(tempFile, normalizedDestPath, "FTP") ?: return false

        // Connect to FTP
        val connectResult = ftpClient.connect(
            host = credentials.server,
            port = credentials.port,
            username = credentials.username,
            password = credentials.password
        )

        return if (connectResult.isFailure) {
            val cause = connectResult.exceptionOrNull()?.message
            Timber.e("downloadFromCloudTo: FTP connection failed - $cause")
            false
        } else {
            try {
                putOverFtp(tempFile, normalizedDestPath, resolvedFileName, credentials, progressCallback)
            } finally {
                ftpClient.disconnect()
            }
        }
    }

    private suspend fun putOverFtp(
        tempFile: File,
        normalizedDestPath: String,
        resolvedFileName: String,
        credentials: NetworkCredentialsResolver.NetworkCredentials,
        progressCallback: ByteProgressCallback?
    ): Boolean {
        val remotePath = extractFtpRemotePath(normalizedDestPath, credentials)
        val remoteFilePath = if (remotePath.isEmpty() || remotePath == "/") {
            resolvedFileName
        } else {
            "$remotePath/$resolvedFileName"
        }

        val uploadResult = try {
            ftpClient.uploadFile(
                remoteFilePath,
                tempFile.inputStream(),
                tempFile.length(),
                progressCallback
            )
        } catch (e: java.io.IOException) {
            Timber.w(e, "downloadFromCloudTo: cloud->FTP transfer failed")
            null
        }

        return when {
            uploadResult == null -> false
            uploadResult.isSuccess -> {
                Timber.i("downloadFromCloudTo: SUCCESS - uploaded to FTP $remoteFilePath")
                true
            }
            else -> {
                Timber.e("downloadFromCloudTo: FTP upload failed - ${uploadResult.exceptionOrNull()?.message}")
                false
            }
        }
    }
}
