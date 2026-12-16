package com.sza.fastmediasorter.data.transfer.strategy

import android.content.Context
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.cloud.CloudAccountAuthRequiredException
import com.sza.fastmediasorter.data.cloud.CloudAccountClient
import com.sza.fastmediasorter.data.cloud.CloudAccountClients
import com.sza.fastmediasorter.data.cloud.CloudFile
import com.sza.fastmediasorter.data.cloud.CloudLocations
import com.sza.fastmediasorter.data.cloud.CloudOwnerAccountResolver
import com.sza.fastmediasorter.data.cloud.CloudProvider
import com.sza.fastmediasorter.data.cloud.CloudResult
import com.sza.fastmediasorter.data.cloud.CloudStorageClient
import com.sza.fastmediasorter.data.cloud.OwnerAccount
import com.sza.fastmediasorter.data.transfer.FileOperationStrategy
import com.sza.fastmediasorter.data.transfer.adaptCloudProgress
import com.sza.fastmediasorter.data.transfer.local.LocalDestinationClassifier
import com.sza.fastmediasorter.data.transfer.local.LocalDestinationWriter
import com.sza.fastmediasorter.data.transfer.local.LocalSink
import com.sza.fastmediasorter.domain.usecase.ByteProgressCallback
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.IOException
import javax.inject.Inject

/**
 * Strategy for cloud:// operations (google_drive, dropbox, onedrive).
 * Handles Cloud↔Local and Cloud↔Cloud transfers; cross-protocol (SMB/SFTP/FTP) goes via temp file.
 *
 * FMSAND-5674: every operation runs in the account its location names, or the account that owns an
 * account-less location through a resource, and ends in [CloudAccountAuthRequiredException] when that
 * account has no session - it never falls back to whichever account is live.
 */
class CloudOperationStrategy @Inject constructor(
    @ApplicationContext private val context: Context,
    private val accountClients: CloudAccountClients,
    private val ownerResolver: CloudOwnerAccountResolver,
    private val stagingDir: com.sza.fastmediasorter.data.local.staging.StagingDirectoryProvider,
    private val stagingRegistry: com.sza.fastmediasorter.data.local.staging.LocalStagingRegistry,
    private val destinationClassifier: LocalDestinationClassifier,
    private val destinationWriter: LocalDestinationWriter
) : FileOperationStrategy {

    override suspend fun copyFile(
        source: String,
        destination: String,
        overwrite: Boolean,
        progressCallback: ByteProgressCallback?
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            val isSourceCloud = supportsProtocol(source)
            val isDestCloud = supportsProtocol(destination)

            when {
                isSourceCloud && !isDestCloud ->
                    downloadCloudToLocal(source, destination, overwrite, progressCallback)
                !isSourceCloud && isDestCloud ->
                    uploadLocalToCloud(source, destination, overwrite, progressCallback)
                isSourceCloud && isDestCloud ->
                    copyCloudToCloud(source, destination, overwrite, progressCallback)
                else -> Result.failure(IllegalArgumentException("At least one path must be cloud://"))
            }
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "CloudOperationStrategy: Copy failed - $source -> $destination")
            Result.failure(e)
        }
    }

    override suspend fun moveFile(source: String, destination: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            if (source == destination) {
                return@withContext Result.failure(IllegalArgumentException("Source and destination are the same"))
            }
            val isSourceCloud = supportsProtocol(source)
            val isDestCloud = supportsProtocol(destination)
            if (isSourceCloud && isDestCloud) {
                performCloudToCloudMove(source, destination)
            } else {
                // Cross-protocol move: copy without silent overwrite, then delete source
                val copyResult = copyFile(source, destination, overwrite = false, progressCallback = null)
                if (copyResult.isFailure) {
                    Result.failure(copyResult.exceptionOrNull() ?: Exception("Copy failed"))
                } else {
                    deleteFile(source)
                }
            }
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "CloudOperationStrategy: Move failed - $source -> $destination")
            Result.failure(e)
        }
    }

    private suspend fun performCloudToCloudMove(source: String, destination: String): Result<Unit> {
        val src = parseCloudUri(source)
        val dst = parseCloudUri(destination)
        return when {
            src == null -> Result.failure(Exception("Failed to parse cloud source: $source"))
            dst == null -> Result.failure(Exception("Failed to parse cloud destination: $destination"))
            !sameProviderAndAccount(src, dst) -> {
                val copyResult = copyCloudToCloud(
                    source = source,
                    destination = destination,
                    overwrite = false,
                    progressCallback = null
                )
                if (copyResult.isFailure) {
                    Result.failure(copyResult.exceptionOrNull() ?: Exception("Copy failed"))
                } else {
                    deleteFile(source)
                }
            }
            isSameCloudLocation(src, dst) ->
                Result.failure(IllegalArgumentException("Source and destination folder are identical"))
            else -> performSameProviderMove(src, dst)
        }
    }

    private suspend fun performSameProviderMove(src: CloudUriInfo, dst: CloudUriInfo): Result<Unit> {
        val client = getClientOrThrow(src)
        val (dstParent, dstName) = splitParentAndName(dst)
        return when (val moved = client.moveFile(src.idOrPath, dstParent)) {
            is CloudResult.Success -> {
                if (dstName != null && moved.data.name != dstName) {
                    client.renameFile(moved.data.id, dstName)
                }
                Result.success(Unit)
            }
            is CloudResult.Error -> Result.failure(Exception(moved.message, moved.cause))
        }
    }

    override suspend fun deleteFile(path: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            if (!supportsProtocol(path)) {
                return@withContext Result.failure(IllegalArgumentException("Path must be cloud://: $path"))
            }

            val info = parseCloudUri(path)
                ?: return@withContext Result.failure(Exception("Failed to parse cloud path: $path"))

            val client = getClientOrThrow(info)

            when (val result = client.deleteFile(info.idOrPath)) {
                is CloudResult.Success -> Result.success(Unit)
                is CloudResult.Error -> Result.failure(Exception(result.message, result.cause))
            }
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "CloudOperationStrategy: Delete failed - $path")
            Result.failure(e)
        }
    }

    override suspend fun exists(path: String): Result<Boolean> = withContext(Dispatchers.IO) {
        try {
            if (!supportsProtocol(path)) {
                return@withContext Result.success(false)
            }

            val info = parseCloudUri(path)
                ?: return@withContext Result.failure(Exception("Failed to parse cloud path: $path"))

            val client = getClientOrThrow(info)

            // A (parent, name) pair is asked by name; a single segment can only be asked by its address.
            val (parentId, name) = splitParentAndName(info)
            if (name != null) {
                nameQueryResult(client.fileExists(name, parentId))
            } else {
                addressQueryResult(client.getFileMetadata(info.idOrPath))
            }
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "CloudOperationStrategy: Exists check failed - $path")
            Result.failure(e)
        }
    }

    override suspend fun createDirectory(path: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val info = parseCloudUri(path)
                ?: return@withContext Result.failure(Exception("Failed to parse cloud path: $path"))
            
            val client = getClientOrThrow(info)
            // Dropbox addresses are hierarchical from root "", so one segment names a folder in root.
            val singleDropboxSegment = if (info.provider == CloudProvider.DROPBOX) {
                info.segments.singleOrNull()
            } else {
                null
            }
            val (parentId, name) = if (singleDropboxSegment != null) {
                "" to singleDropboxSegment
            } else {
                splitParentAndName(info)
            }
            
            if (name == null) {
                return@withContext Result.failure(Exception("Cannot create root directory"))
            }

            when (val result = client.createFolder(name, parentId.ifBlank { null })) {
                is CloudResult.Success -> Result.success(Unit)
                is CloudResult.Error -> Result.failure(Exception(result.message, result.cause))
            }
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "CloudOperationStrategy: Create directory failed - $path")
            Result.failure(e)
        }
    }

    override suspend fun createTextFile(
        parentPath: String,
        fileName: String,
        content: String,
        resourceId: Long
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            // S0189: defer file creation - see SmbOperationStrategy.createTextFile.
            val dir = stagingDir.directoryFor(com.sza.fastmediasorter.data.local.staging.StagedKind.TEXT_NOTE)
            val localFile = File(dir, "${resourceId}_${fileName}")
            stagingRegistry.register(
                file = localFile,
                targetResourceId = resourceId,
                targetParentPath = parentPath,
                intendedName = fileName,
                kind = com.sza.fastmediasorter.data.local.staging.StagedKind.TEXT_NOTE,
            )
            Result.success(localFile.absolutePath)
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "CloudOperationStrategy.createTextFile failed - parent=$parentPath name=$fileName")
            Result.failure(e)
        }
    }

    override suspend fun writeFile(path: String, content: String): Result<Unit> = withContext(Dispatchers.IO) {
        val tempFile = File.createTempFile("cloud_write", ".tmp", context.cacheDir)
        try {
             tempFile.writeText(content)
             uploadLocalToCloud(tempFile.absolutePath, path, overwrite = true, progressCallback = null).map { }
        } catch (e: Exception) {
             e.rethrowIfCancellation()
             Result.failure(e)
        } finally {
             tempFile.delete()
        }
    }

    override suspend fun readFile(path: String): Result<String> = withContext(Dispatchers.IO) {
        val tempFile = File.createTempFile("cloud_read", ".tmp", context.cacheDir)
        try {
             val result = downloadCloudToLocal(
                 cloudPath = path,
                 localPath = tempFile.absolutePath,
                 overwrite = true,
                 progressCallback = null
             )
             if (result.isSuccess) {
                 Result.success(tempFile.readText())
             } else {
                 Result.failure(Exception("Download failed: ${result.exceptionOrNull()?.message}"))
             }
        } catch (e: Exception) {
             e.rethrowIfCancellation()
             Result.failure(e)
        } finally {
             tempFile.delete()
        }
    }

    override suspend fun listFiles(path: String): Result<List<String>> = withContext(Dispatchers.IO) {
        try {
            val info = parseCloudUri(path)
                ?: return@withContext Result.failure(Exception("Failed to parse cloud path: $path"))
            
            val client = getClientOrThrow(info)
            // Use idOrPath as folderId. If blank/root, pass null.
            val folderId = if (info.idOrPath.isBlank() || info.idOrPath == "/") null else info.idOrPath
            
            val allFiles = mutableListOf<String>()
            var pageToken: String? = null
            
            do {
                when (val result = client.listFiles(folderId, pageToken)) {
                    is CloudResult.Success -> {
                        val (files, nextToken) = result.data
                        files.forEach { file ->
                             val id = file.id
                             if (id.isNotBlank()) {
                                 allFiles.add(CloudLocations.format(info.provider, info.accountKey, id))
                             }
                        }
                        pageToken = nextToken
                    }
                    is CloudResult.Error -> {
                        return@withContext Result.failure(Exception("List files failed: ${result.message}"))
                    }
                }
            } while (pageToken != null)
            
            Result.success(allFiles)
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "CloudOperationStrategy: listFiles failed - $path")
            Result.failure(e)
        }
    }

    override fun supportsProtocol(path: String) = path.startsWith("cloud://") || path.startsWith("cloud:/")

    override fun getProtocolName(): String = "cloud"

    private suspend fun downloadCloudToLocal(
        cloudPath: String,
        localPath: String,
        overwrite: Boolean,
        progressCallback: ByteProgressCallback?
    ): Result<String> {
        val info = parseCloudUri(cloudPath)
        val category = if (info != null) destinationClassifier.classify(localPath) else null
        val sinkResult = category?.let { destinationWriter.open(it, overwrite = overwrite) }
        val sink = sinkResult?.getOrNull()
        return if (info == null) {
            Result.failure(Exception("Failed to parse cloud path: $cloudPath"))
        } else if (sink == null) {
            val error = sinkResult?.exceptionOrNull() ?: Exception("Failed to open destination")
            Timber.e(error, "CloudOperationStrategy: writer.open failed for $localPath")
            Result.failure(error)
        } else {
            val client = getClientOrThrow(info)
            val progressScope = CoroutineScope(currentCoroutineContext())
            streamDownloadToSink(client, info.fileIdForDownload, localPath, sink, progressCallback, progressScope)
        }
    }

    private suspend fun streamDownloadToSink(
        client: CloudStorageClient,
        fileId: String,
        localPath: String,
        sink: LocalSink,
        progressCallback: ByteProgressCallback?,
        progressScope: CoroutineScope
    ): Result<String> = try {
        val result = client.downloadFile(
            fileId = fileId,
            outputStream = sink.outputStream,
            progressCallback = adaptCloudProgress(progressCallback, progressScope)
        )
        when (result) {
            is CloudResult.Success -> sink.commit().fold(
                onSuccess = { Result.success(localPath) },
                onFailure = { err -> Result.failure(err) }
            )
            is CloudResult.Error -> {
                sink.abort()
                Result.failure(Exception(result.message, result.cause))
            }
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        sink.abort()
        throw e
    } catch (e: Throwable) {
        sink.abort()
        Result.failure(e)
    }

    private suspend fun uploadLocalToCloud(
        localPath: String,
        cloudDestPath: String,
        overwrite: Boolean,
        progressCallback: ByteProgressCallback?
    ): Result<String> {
        val info = parseCloudUri(cloudDestPath)
            ?: return Result.failure(Exception("Failed to parse cloud destination: $cloudDestPath"))

        val client = getClientOrThrow(info)
        val localFile = File(localPath)
        if (!localFile.exists()) {
            return Result.failure(Exception("Source file does not exist: $localPath"))
        }

        val (parentId, fileName) = splitParentAndName(info)
        val targetName = fileName ?: localFile.name

        if (!overwrite) {
            cloudOverwriteRefusal(client.fileExists(targetName, parentId), cloudDestPath)
                ?.let { return Result.failure(it) }
        }

        val mimeType = guessMimeType(targetName)
        val progressScope = CoroutineScope(currentCoroutineContext())
        return try {
            localFile.inputStream().use { input ->
                when (val result = client.uploadFile(
                    inputStream = input,
                    fileName = targetName,
                    mimeType = mimeType,
                    parentFolderId = parentId.ifBlank { null },
                    fileSize = localFile.length(),
                    overwrite = overwrite,
                    // S0730: throttle via the shared adapter (see downloadCloudToLocal) rather than a
                    // raw coroutine per progress tick.
                    progressCallback = adaptCloudProgress(progressCallback, progressScope)
                )) {
                    is CloudResult.Success -> Result.success(cloudDestPath)
                    is CloudResult.Error -> Result.failure(Exception(result.message, result.cause))
                }
            }
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Result.failure(e)
        }
    }

    private suspend fun copyCloudToCloud(
        source: String,
        destination: String,
        overwrite: Boolean,
        progressCallback: ByteProgressCallback?
    ): Result<String> {
        if (source == destination) {
            return Result.failure(IllegalArgumentException("Source and destination are the same"))
        }
        val src = parseCloudUri(source)
            ?: return Result.failure(Exception("Failed to parse cloud source: $source"))
        val dst = parseCloudUri(destination)
            ?: return Result.failure(Exception("Failed to parse cloud destination: $destination"))

        // Two accounts of one provider cannot share a native copy: it runs on one client, so it would
        // copy inside one account. Different accounts take the download-then-upload route below.
        if (sameProviderAndAccount(src, dst)) {
            val client = getClientOrThrow(src)
            val (dstParent, dstName) = splitParentAndName(dst)
            if (isSameCloudLocation(src, dst)) {
                return Result.failure(IllegalArgumentException("Source and destination folder are identical"))
            }

            if (!overwrite && dstName != null) {
                cloudOverwriteRefusal(client.fileExists(dstName, dstParent), destination)
                    ?.let { return Result.failure(it) }
            }

            return when (val copied = client.copyFile(src.idOrPath, dstParent, dstName)) {
                is CloudResult.Success -> Result.success(destination)
                is CloudResult.Error -> Result.failure(Exception(copied.message, copied.cause))
            }
        }

        // Cross-provider or cross-account: download to temp, then upload.
        val tempFile = File.createTempFile("cloud_copy_", ".tmp", context.cacheDir)
        return try {
            val downloadResult = downloadCloudToLocal(
                cloudPath = source,
                localPath = tempFile.absolutePath,
                overwrite = true,
                progressCallback = progressCallback
            )
            if (downloadResult.isFailure) {
                return downloadResult
            }
            uploadLocalToCloud(tempFile.absolutePath, destination, overwrite, progressCallback)
        } finally {
            runCatching { tempFile.delete() }
        }
    }

    private suspend fun getClientOrThrow(info: CloudUriInfo): CloudStorageClient {
        val account = resolvedAccount(info)
        Timber.d("FMSAND-5674: op client provider=${info.provider} named=${account != null}")
        return when (val acquired = accountClients.acquire(info.provider, account)) {
            is CloudAccountClient.Ready -> acquired.client
            is CloudAccountClient.AuthRequired -> throw CloudAccountAuthRequiredException(info.provider, account)
        }
    }

    /** The client of the location's account with a session; null when that account needs a sign-in. */
    internal suspend fun authenticatedClient(info: CloudUriInfo): CloudStorageClient? = try {
        (accountClients.acquire(info.provider, resolvedAccount(info)) as? CloudAccountClient.Ready)?.client
    } catch (e: CloudAccountAuthRequiredException) {
        Timber.w(e, "CloudOperationStrategy: no unambiguous account for a %s location", info.provider)
        null
    }

    /**
     * The account a location belongs to: the one it names, else its owner among the stored cloud
     * resources, else null for the provider's default account. Two accounts that could both own an
     * account-less location end in a sign-in request - guessing one is the wrong-account bug itself.
     */
    private suspend fun resolvedAccount(info: CloudUriInfo): String? =
        info.accountKey ?: when (val owner = ownerResolver.accountFor(info.provider, info.idOrPath)) {
            is OwnerAccount.Account -> owner.key
            OwnerAccount.None -> null
            OwnerAccount.Ambiguous -> throw CloudAccountAuthRequiredException(info.provider, null)
        }

    private suspend fun sameProviderAndAccount(src: CloudUriInfo, dst: CloudUriInfo): Boolean =
        src.provider == dst.provider && resolvedAccount(src).equals(resolvedAccount(dst), ignoreCase = true)

    override suspend fun deleteDirectory(
        path: String,
        progressCallback: ((Int, Int, String) -> Unit)?
    ): Result<Int> = withContext(Dispatchers.IO) {
        try {
            if (!supportsProtocol(path)) {
                return@withContext Result.failure(IllegalArgumentException("Not a cloud path: $path"))
            }
            
            val info = parseCloudUri(path)
                ?: return@withContext Result.failure(Exception("Failed to parse cloud path: $path"))
            
            val client = getClientOrThrow(info)
            val allFiles = mutableListOf<Pair<String, String>>() // id to name
            collectCloudFiles(client, info.idOrPath, allFiles)

            var deletedCount = 0
            for ((fileId, fileName) in allFiles.reversed()) {
                progressCallback?.invoke(deletedCount, allFiles.size, fileName)
                when (client.deleteFile(fileId)) {
                    is CloudResult.Success -> deletedCount++
                    is CloudResult.Error -> Timber.w("Failed to delete cloud file: $fileId")
                }
            }
            when (client.deleteFile(info.idOrPath)) {
                is CloudResult.Success -> deletedCount++
                is CloudResult.Error -> Timber.w("Failed to delete cloud directory: ${info.idOrPath}")
            }
            
            Timber.d("CloudOperationStrategy: Deleted directory $path ($deletedCount items)")
            Result.success(deletedCount)
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "CloudOperationStrategy: Delete directory failed - $path")
            Result.failure(e)
        }
    }

    override suspend fun renameDirectory(
        oldPath: String,
        newPath: String
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            if (!supportsProtocol(oldPath) || !supportsProtocol(newPath)) {
                return@withContext Result.failure(IllegalArgumentException("Both paths must be cloud"))
            }
            
            val oldInfo = parseCloudUri(oldPath)
                ?: return@withContext Result.failure(Exception("Failed to parse source path: $oldPath"))
            val newInfo = parseCloudUri(newPath)
                ?: return@withContext Result.failure(Exception("Failed to parse destination path: $newPath"))
            
            // Must be same provider and, FMSAND-5674, the same account
            if (!sameProviderAndAccount(oldInfo, newInfo)) {
                return@withContext Result.failure(IllegalArgumentException("Cannot rename across cloud accounts"))
            }

            val client = getClientOrThrow(oldInfo)
            val newName = newInfo.segments.lastOrNull() ?: newInfo.idOrPath.substringAfterLast('/')
            
            when (val result = client.renameFile(oldInfo.idOrPath, newName)) {
                is CloudResult.Success -> {
                    Timber.d("CloudOperationStrategy: Renamed directory $oldPath -> $newPath")
                    Result.success(newPath)
                }
                is CloudResult.Error -> Result.failure(Exception(result.message, result.cause))
            }
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "CloudOperationStrategy: Rename directory failed - $oldPath -> $newPath")
            Result.failure(e)
        }
    }
    
    override suspend fun copyDirectory(
        source: String,
        destination: String,
        progressCallback: ((Int, Int, String) -> Unit)?
    ): Result<Int> = withContext(Dispatchers.IO) {
        try {
            if (!supportsProtocol(source)) {
                return@withContext Result.failure(IllegalArgumentException("Source must be cloud path"))
            }
            
            val sourceInfo = parseCloudUri(source)
                ?: return@withContext Result.failure(Exception("Failed to parse source path: $source"))
            
            val sourceClient = getClientOrThrow(sourceInfo)
            val allFiles = mutableListOf<Triple<String, String, String>>() // id, name, relativePath
            collectCloudFilesWithPath(sourceClient, sourceInfo.idOrPath, "", allFiles)
            createDirectory(destination).onFailure { return@withContext Result.failure(it) }
            var copiedCount = 0
            var firstFailure: Throwable? = null
            val sep = if (destination.endsWith('/')) "" else "/"
            for ((fileId, fileName, relativePath) in allFiles) {
                val destFilePath = "$destination$sep$relativePath$fileName"
                progressCallback?.invoke(copiedCount, allFiles.size, fileName)
                if (relativePath.isNotEmpty()) {
                    createDirectory("$destination$sep$relativePath".trimEnd('/'))
                }
                val fullSourcePath = CloudLocations.format(sourceInfo.provider, sourceInfo.accountKey, fileId)
                copyFile(fullSourcePath, destFilePath, overwrite = false, progressCallback = null)
                    .onSuccess { copiedCount++ }
                    .onFailure { if (firstFailure == null) firstFailure = it }
            }

            Timber.d("CloudOperationStrategy: Copied directory $source -> $destination ($copiedCount files)")
            directoryCopyVerdict(copiedCount, allFiles.size, firstFailure)
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "CloudOperationStrategy: Copy directory failed - $source -> $destination")
            Result.failure(e)
        }
    }

    override suspend fun isDirectory(path: String): Result<Boolean> = withContext(Dispatchers.IO) {
        try {
            if (!supportsProtocol(path)) {
                return@withContext Result.failure(IllegalArgumentException("Not a cloud path: $path"))
            }
            
            val info = parseCloudUri(path)
                ?: return@withContext Result.failure(Exception("Failed to parse cloud path: $path"))
            
            val client = getClientOrThrow(info)

            when (val result = client.getFileMetadata(info.idOrPath)) {
                is CloudResult.Success -> Result.success(result.data.isFolder)
                is CloudResult.Error -> Result.failure(Exception(result.message, result.cause))
            }
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "CloudOperationStrategy: isDirectory check failed - $path")
            Result.failure(e)
        }
    }
    
    override suspend fun getDirectoryInfo(path: String): Result<com.sza.fastmediasorter.data.transfer.DirectoryInfo> = withContext(Dispatchers.IO) {
        try {
            if (!supportsProtocol(path)) {
                return@withContext Result.failure(IllegalArgumentException("Not a cloud path: $path"))
            }
            
            val info = parseCloudUri(path)
                ?: return@withContext Result.failure(Exception("Failed to parse cloud path: $path"))
            
            val client = getClientOrThrow(info)

            val metadata = when (val result = client.getFileMetadata(info.idOrPath)) {
                is CloudResult.Success -> result.data
                is CloudResult.Error -> return@withContext Result.failure(Exception(result.message, result.cause))
            }
            if (!metadata.isFolder) {
                return@withContext Result.failure(IllegalArgumentException("Path is not a directory: $path"))
            }
            // The count is informational, so an unreadable folder still reports its metadata.
            val childCount = try {
                listAllChildren(client, info.idOrPath).size
            } catch (e: IOException) {
                Timber.w(e, "CloudOperationStrategy: child count unavailable - $path")
                0
            }
            
            Result.success(
                com.sza.fastmediasorter.data.transfer.DirectoryInfo(
                    path = path,
                    name = metadata.name,
                    childCount = childCount,
                    totalSize = metadata.size,
                    lastModified = metadata.modifiedDate
                )
            )
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "CloudOperationStrategy: getDirectoryInfo failed - $path")
            Result.failure(e)
        }
    }
}

/** S5196: a failed name query stays a failure; only the provider's own answer says "absent". */
private fun nameQueryResult(query: CloudResult<Boolean>): Result<Boolean> = when (query) {
    is CloudResult.Success -> Result.success(query.data)
    is CloudResult.Error -> Result.failure(Exception(query.message, query.cause))
}

/** S5196: a metadata query confirms absence only when the provider answered "no such item". */
private fun addressQueryResult(query: CloudResult<CloudFile>): Result<Boolean> = when (query) {
    is CloudResult.Success -> Result.success(true)
    is CloudResult.Error ->
        if (query.isNotFound) Result.success(false) else Result.failure(Exception(query.message, query.cause))
}

/** S5196: why a cloud write without overwrite must not go ahead; null when the name is confirmed free. */
private fun cloudOverwriteRefusal(query: CloudResult<Boolean>, destination: String): Throwable? = when (query) {
    is CloudResult.Success ->
        if (query.data) Exception("Destination file already exists: $destination") else null
    is CloudResult.Error ->
        IOException("Could not check whether $destination exists: ${query.message}", query.cause)
}

private fun isSameCloudLocation(src: CloudUriInfo, dst: CloudUriInfo): Boolean {
    if (src.idOrPath == dst.idOrPath) return true
    val (srcParent, srcName) = splitParentAndName(src)
    val (dstParent, dstName) = splitParentAndName(dst)
    return srcParent == dstParent && (dstName == null || dstName == srcName)
}

private suspend fun collectCloudFiles(
    client: CloudStorageClient,
    folderId: String,
    result: MutableList<Pair<String, String>>
) {
    for (file in listAllChildren(client, folderId)) {
        if (file.isFolder) {
            collectCloudFiles(client, file.id, result)
        }
        result.add(file.id to file.name)
    }
}

private suspend fun collectCloudFilesWithPath(
    client: CloudStorageClient,
    folderId: String,
    currentPath: String,
    result: MutableList<Triple<String, String, String>>
) {
    for (file in listAllChildren(client, folderId)) {
        if (file.isFolder) {
            val newPath = if (currentPath.isEmpty()) "${file.name}/" else "$currentPath${file.name}/"
            collectCloudFilesWithPath(client, file.id, newPath, result)
        } else {
            result.add(Triple(file.id, file.name, currentPath))
        }
    }
}

private suspend fun listAllChildren(client: CloudStorageClient, folderId: String): List<CloudFile> {
    val children = mutableListOf<CloudFile>()
    var pageToken: String? = null
    do {
        when (val page = client.listFiles(folderId, pageToken)) {
            is CloudResult.Success -> {
                children += page.data.first
                pageToken = page.data.second
            }
            is CloudResult.Error -> throw listingFailure(folderId, page.message)
        }
    } while (pageToken != null)
    return children
}
