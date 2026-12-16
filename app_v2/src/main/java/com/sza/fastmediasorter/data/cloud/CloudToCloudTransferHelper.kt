package com.sza.fastmediasorter.data.cloud

import android.content.Context
import timber.log.Timber
import java.io.File
import java.io.FileInputStream

/**
 * Owns inter-provider cloud file operations for CloudFileOperationHandler:
 * - delete by cloud path;
 * - copy (native same-provider; cross-provider download-to-temp + upload);
 * - move (native same-provider; cross-provider = copy + delete; also fallback when native move fails).
 *
 * Extracted to keep CloudFileOperationHandler below the 1000-line cap.
 */
class CloudToCloudTransferHelper(
    private val context: Context,
    private val cloudPathParser: CloudPathParser,
    private val cloudAuthHelper: CloudAuthenticationHelper
) {

    /** Delete file at a cloud path. Returns true on success. */
    suspend fun deleteFromCloud(cloudPath: String): Boolean {
        Timber.d("deleteFromCloud: $cloudPath")

        val pathInfo = cloudPathParser.parseCloudPath(cloudPath)
        if (pathInfo == null) {
            Timber.e("deleteFromCloud: Failed to parse cloud path: $cloudPath")
            return false
        }

        val result = cloudAuthHelper.executeWithAutoReauth(pathInfo) { client ->
            client.deleteFile(pathInfo.fileId)
        }

        return when (result) {
            is CloudResult.Success -> {
                Timber.i("deleteFromCloud: SUCCESS")
                true
            }
            is CloudResult.Error -> {
                Timber.e("deleteFromCloud: FAILED - ${result.message}")
                false
            }
            null -> {
                Timber.e("deleteFromCloud: Re-authentication failed or cancelled")
                false
            }
        }
    }

    /** Copy file between cloud folders (same or different providers). Returns destination path or null. */
    suspend fun copyCloudToCloud(
        sourcePath: String,
        destPath: String,
        overwrite: Boolean = false
    ): String? {
        Timber.d("copyCloudToCloud: $sourcePath -> $destPath (overwrite=$overwrite)")
        val sourceInfo = cloudPathParser.parseCloudPath(sourcePath)
        val destInfo = cloudPathParser.parseCloudPath(destPath)
        val sameAccount = sourceInfo != null && destInfo != null && sameProviderAndAccount(sourceInfo, destInfo)
        return if (sourceInfo == null || destInfo == null || isSameCloudTarget(sourceInfo, destInfo, sameAccount)) {
            Timber.w("copyCloudToCloud: invalid or same-folder target ($sourcePath -> $destPath)")
            null
        } else if (sameAccount) {
            copySameProvider(sourceInfo, destInfo, overwrite)
        } else {
            copyCrossProvider(sourcePath, sourceInfo, destInfo, overwrite)
        }
    }

    private suspend fun copySameProvider(
        sourceInfo: CloudPathParser.CloudPathInfo,
        destInfo: CloudPathParser.CloudPathInfo,
        overwrite: Boolean
    ): String? {
        val result = cloudAuthHelper.executeWithAutoReauth(sourceInfo) { client ->
            val sourceName = sourceDisplayNameOrNull(client, sourceInfo)
            val destFolderId = destInfo.folderId ?: "root"
            val refusal = if (overwrite) null else targetNameRefusal(client, sourceName, sourceInfo, destFolderId)
            refusal ?: client.copyFile(sourceInfo.fileId, destFolderId, sourceName)
        }
        return when (result) {
            is CloudResult.Success -> {
                Timber.i("copyCloudToCloud: SUCCESS - native copy")
                CloudLocations.format(destInfo.provider, destInfo.accountKey, result.data.path)
            }
            is CloudResult.Error -> {
                Timber.e("copyCloudToCloud: Native copy FAILED - ${result.message}")
                null
            }
            null -> {
                Timber.e("copyCloudToCloud: Re-authentication failed or cancelled")
                null
            }
        }
    }

    private suspend fun copyCrossProvider(
        sourcePath: String,
        sourceInfo: CloudPathParser.CloudPathInfo,
        destInfo: CloudPathParser.CloudPathInfo,
        overwrite: Boolean
    ): String? {
        Timber.d("copyCloudToCloud: Cross-provider or cross-account copy via temp file")
        val sourceClient = cloudAuthHelper.getCloudClient(sourceInfo)
        val destClient = cloudAuthHelper.getCloudClient(destInfo)
        if (sourceClient == null || destClient == null) return null

        val fileName = sourceDisplayNameOrNull(sourceClient, sourceInfo)
            ?: sourcePath.substringAfterLast('/')
        val tempFile = File.createTempFile("cloud_copy_", ".tmp", context.cacheDir)
        return try {
            val downloadResult = tempFile.outputStream().use { out ->
                sourceClient.downloadFile(sourceInfo.fileId, out, null)
            }
            uploadTempToDest(tempFile, downloadResult, destClient, destInfo, fileName, overwrite)
        } finally {
            tempFile.delete()
        }
    }

    private suspend fun uploadTempToDest(
        tempFile: File,
        downloadResult: CloudResult<Boolean>,
        destClient: CloudStorageClient,
        destInfo: CloudPathParser.CloudPathInfo,
        fileName: String,
        overwrite: Boolean
    ): String? = when (downloadResult) {
        is CloudResult.Error -> {
            Timber.e("copyCloudToCloud: Download FAILED - ${downloadResult.message}")
            null
        }
        is CloudResult.Success -> {
            Timber.d("copyCloudToCloud: Downloaded ${tempFile.length()} bytes from source to temp")
            val mimeType = CloudFileOperationPathUtils.getMimeType(fileName)
            val uploadResult = FileInputStream(tempFile).use { input ->
                destClient.uploadFile(
                    inputStream = input,
                    fileName = fileName,
                    mimeType = mimeType,
                    parentFolderId = destInfo.folderId,
                    fileSize = tempFile.length(),
                    overwrite = overwrite,
                    progressCallback = null
                )
            }
            when (uploadResult) {
                is CloudResult.Success -> {
                    Timber.i("copyCloudToCloud: SUCCESS - ${tempFile.length()} bytes copied between providers")
                    CloudLocations.format(destInfo.provider, destInfo.accountKey, uploadResult.data.path)
                }
                is CloudResult.Error -> {
                    Timber.e("copyCloudToCloud: Upload FAILED - ${uploadResult.message}")
                    null
                }
            }
        }
    }

    /**
     * S5196: why a native copy or move without overwrite must not go ahead; null when the source's
     * name is confirmed free in [folderId]. A name that cannot be learned or asked about refuses.
     */
    private suspend fun targetNameRefusal(
        client: CloudStorageClient,
        displayName: String?,
        sourceInfo: CloudPathParser.CloudPathInfo,
        folderId: String
    ): CloudResult.Error? {
        // A path-form file id ends with the name; a single segment is a provider id and names nothing.
        val name = displayName
            ?: sourceInfo.fileId.takeIf { '/' in it }?.substringAfterLast('/')
            ?: return CloudResult.Error("Source name unavailable, the destination cannot be checked")
        return when (val query = client.fileExists(name, folderId)) {
            is CloudResult.Error -> query
            is CloudResult.Success -> if (query.data) CloudResult.Error("Destination file already exists") else null
        }
    }

    /**
     * The source's display name from metadata - a source path's last segment is a provider file
     * id, not a name. Null when the lookup fails; each caller owns its own degradation.
     */
    private suspend fun sourceDisplayNameOrNull(
        client: CloudStorageClient,
        sourceInfo: CloudPathParser.CloudPathInfo
    ): String? {
        return when (val metadata = client.getFileMetadata(sourceInfo.fileId)) {
            is CloudResult.Success -> metadata.data.name
            is CloudResult.Error -> {
                Timber.w("copyCloudToCloud: no source metadata (${metadata.message})")
                null
            }
        }
    }

    /**
     * Move file between cloud folders. Uses native move for same-provider; for cross-provider
     * (or when native move fails) falls back to copy + delete.
     */
    suspend fun moveCloudToCloud(
        sourcePath: String,
        destPath: String,
        overwrite: Boolean = false
    ): String? {
        Timber.d("moveCloudToCloud: $sourcePath -> $destPath (overwrite=$overwrite)")
        val sourceInfo = cloudPathParser.parseCloudPath(sourcePath)
        val destInfo = cloudPathParser.parseCloudPath(destPath)
        val sameAccount = sourceInfo != null && destInfo != null && sameProviderAndAccount(sourceInfo, destInfo)
        return when {
            sourceInfo == null || destInfo == null || isSameCloudTarget(sourceInfo, destInfo, sameAccount) -> {
                Timber.w("moveCloudToCloud: invalid or same-folder target ($sourcePath -> $destPath)")
                null
            }
            !sameAccount -> {
                Timber.w("moveCloudToCloud: cross-provider or cross-account, fallback to copy+delete")
                val copied = copyCloudToCloud(sourcePath, destPath, overwrite)
                if (copied != null && deleteFromCloud(sourcePath)) copied else null
            }
            else -> moveSameProvider(sourcePath, destPath, sourceInfo, destInfo, overwrite)
        }
    }

    private suspend fun moveSameProvider(
        sourcePath: String,
        destPath: String,
        sourceInfo: CloudPathParser.CloudPathInfo,
        destInfo: CloudPathParser.CloudPathInfo,
        overwrite: Boolean
    ): String? {
        val result = cloudAuthHelper.executeWithAutoReauth(sourceInfo) { client ->
            val destFolderId = destInfo.folderId ?: "root"
            val refusal = if (overwrite) {
                null
            } else {
                targetNameRefusal(client, sourceDisplayNameOrNull(client, sourceInfo), sourceInfo, destFolderId)
            }
            refusal ?: client.moveFile(sourceInfo.fileId, destFolderId)
        }
        return when (result) {
            is CloudResult.Success -> {
                Timber.i("moveCloudToCloud: SUCCESS - native move")
                CloudLocations.format(destInfo.provider, destInfo.accountKey, result.data.path)
            }
            is CloudResult.Error -> {
                Timber.w("moveCloudToCloud: Native move failed (${result.message}), fallback to copy+delete")
                val copied = copyCloudToCloud(sourcePath, destPath, overwrite)
                if (copied != null && deleteFromCloud(sourcePath)) copied else null
            }
            null -> {
                Timber.e("moveCloudToCloud: Re-authentication failed or cancelled")
                null
            }
        }
    }

    private suspend fun sameProviderAndAccount(
        sourceInfo: CloudPathParser.CloudPathInfo,
        destInfo: CloudPathParser.CloudPathInfo
    ): Boolean = sourceInfo.provider == destInfo.provider &&
        cloudAuthHelper.ownerAccount(sourceInfo).isSameAccountAs(cloudAuthHelper.ownerAccount(destInfo))

    /** Equal paths name one folder only inside one account; two accounts' equal paths are different folders. */
    private fun isSameCloudTarget(
        sourceInfo: CloudPathParser.CloudPathInfo,
        destInfo: CloudPathParser.CloudPathInfo,
        sameAccount: Boolean
    ): Boolean = when {
        sourceInfo.provider != destInfo.provider || !sameAccount -> false
        sourceInfo.fileId == destInfo.fileId -> true
        sourceInfo.provider == CloudProvider.DROPBOX -> {
            val srcParent = sourceInfo.fileId.substringBeforeLast('/', "")
            val dstNormalized = "/" + destInfo.fileId.trimStart('/')
            srcParent == dstNormalized || sourceInfo.fileId == dstNormalized
        }
        else -> !sourceInfo.folderId.isNullOrEmpty() &&
            sourceInfo.folderId == destInfo.folderId &&
            destInfo.fileId == destInfo.folderId
    }
}
