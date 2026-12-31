package com.sza.fastmediasorter.data.cloud

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.network.ConnectionThrottleManager
import com.sza.fastmediasorter.data.network.SmbClient
import com.sza.fastmediasorter.data.network.model.SmbResult
import com.sza.fastmediasorter.data.remote.ftp.FtpClient
import com.sza.fastmediasorter.data.remote.sftp.SftpClient
import com.sza.fastmediasorter.data.transfer.AtomicFileOperationStrategy
import com.sza.fastmediasorter.data.transfer.BaseFileOperationHandler
import com.sza.fastmediasorter.data.transfer.FileExistsException
import com.sza.fastmediasorter.data.transfer.FileOperationStrategy
import com.sza.fastmediasorter.data.transfer.adaptCloudProgress
import com.sza.fastmediasorter.data.transfer.local.LocalDestinationClassifier
import com.sza.fastmediasorter.data.transfer.local.LocalDestinationWriter
import com.sza.fastmediasorter.data.transfer.strategy.CloudOperationStrategy
import com.sza.fastmediasorter.data.transfer.strategy.FtpOperationStrategy
import com.sza.fastmediasorter.data.transfer.strategy.LocalOperationStrategy
import com.sza.fastmediasorter.data.transfer.strategy.SftpOperationStrategy
import com.sza.fastmediasorter.data.transfer.strategy.SmbOperationStrategy
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.repository.NetworkCredentialsRepository
import com.sza.fastmediasorter.domain.usecase.ByteProgressCallback
import com.sza.fastmediasorter.domain.usecase.FileOperation
import com.sza.fastmediasorter.domain.usecase.FileOperationResult
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton

private const val UPLOAD_RETRY_SHORT_PAUSE_MS = 2_000L
private const val UPLOAD_RETRY_LONG_PAUSE_MS = 5_000L

/** S1361: one network hiccup used to drop the file from the batch silently; give it two more chances. */
private val UPLOAD_RETRY_DELAYS_MS = listOf(UPLOAD_RETRY_SHORT_PAUSE_MS, UPLOAD_RETRY_LONG_PAUSE_MS)
private val UPLOAD_MAX_ATTEMPTS = UPLOAD_RETRY_DELAYS_MS.size + 1

/**
 * S5258: the upload round trip is the whole per-file cost of a local-to-cloud move, so multi-file
 * batches upload this many files at once. Kept small to hold request pressure far below the
 * provider's per-user quota. FMSAND-5674: each upload resolves its own account client, so uploads
 * in different accounts run side by side without sharing a session.
 */
private const val CLOUD_MOVE_UPLOAD_CONCURRENCY = 3

/** Copy/move/delete for cloud resources, including local SAF folders. */
@Singleton
@Suppress("LongParameterList")
class CloudFileOperationHandler @Inject constructor(
    @ApplicationContext context: Context,
    private val cloudOperationStrategy: CloudOperationStrategy,
    private val smbClient: SmbClient,
    private val sftpClient: SftpClient,
    private val ftpClient: FtpClient,
    private val credentialsRepository: NetworkCredentialsRepository,
    private val endpointResolver: com.sza.fastmediasorter.data.remote.sftp.SftpEndpointResolver,
    private val cloudPathParser: CloudPathParser,
    private val networkCredentialsResolver: NetworkCredentialsResolver,
    private val cloudAuthHelper: CloudAuthenticationHelper,
    private val stagingDir: com.sza.fastmediasorter.data.local.staging.StagingDirectoryProvider,
    private val stagingRegistry: com.sza.fastmediasorter.data.local.staging.LocalStagingRegistry,
    private val destinationClassifier: LocalDestinationClassifier,
    private val destinationWriter: LocalDestinationWriter
) : BaseFileOperationHandler(context) {

    private val pathUtils = CloudFileOperationPathUtils(cloudPathParser)
    private val cloudToCloud = CloudToCloudTransferHelper(context, cloudPathParser, cloudAuthHelper)

    // Built here rather than injected: every collaborator it needs is already a parameter above, and the
    // constructor is long enough that widening it again buys nothing. The class is stateless, so the
    // instance Hilt hands to share materialization and this one are interchangeable (S0494).
    private val cloudDownloadUseCase = CloudDownloadUseCase(
        context = context,
        smbClient = smbClient,
        sftpClient = sftpClient,
        ftpClient = ftpClient,
        cloudPathParser = cloudPathParser,
        networkCredentialsResolver = networkCredentialsResolver,
        cloudAuthHelper = cloudAuthHelper
    )

    private val cloudStrategy: FileOperationStrategy = AtomicFileOperationStrategy(
        cloudOperationStrategy,
        destinationClassifier = destinationClassifier,
        enableAtomic = true
    )

    private val smbStrategy: FileOperationStrategy = AtomicFileOperationStrategy(
        SmbOperationStrategy(context, smbClient, credentialsRepository, stagingDir, stagingRegistry, destinationClassifier, destinationWriter),
        destinationClassifier = destinationClassifier,
        enableAtomic = true
    )

    private val sftpStrategy: FileOperationStrategy = AtomicFileOperationStrategy(
        SftpOperationStrategy(
            context, sftpClient, credentialsRepository, endpointResolver,
            stagingDir, stagingRegistry, destinationClassifier, destinationWriter
        ),
        destinationClassifier = destinationClassifier,
        enableAtomic = true
    )

    private val ftpStrategy: FileOperationStrategy = AtomicFileOperationStrategy(
        FtpOperationStrategy(context, ftpClient, credentialsRepository, stagingDir, stagingRegistry, destinationClassifier, destinationWriter),
        destinationClassifier = destinationClassifier,
        enableAtomic = true
    )

    private val localStrategy: FileOperationStrategy = AtomicFileOperationStrategy(
        LocalOperationStrategy(context, stagingRegistry),
        destinationClassifier = destinationClassifier,
        enableAtomic = true
    )

    override fun getStrategies(): List<FileOperationStrategy> {
        return listOf(cloudStrategy, smbStrategy, sftpStrategy, ftpStrategy, localStrategy)
    }

    // Helper methods delegated to CloudFileOperationPathUtils
    private fun getResourceType(path: String): ResourceType = pathUtils.getResourceType(path)
    private fun isNetworkPath(path: String): Boolean = pathUtils.isNetworkPath(path)
    private fun normalizeNetworkPath(path: String): String = pathUtils.normalizeNetworkPath(path)
    private fun extractSftpRemotePath(path: String, credentials: NetworkCredentialsResolver.NetworkCredentials): String =
        pathUtils.extractSftpRemotePath(path, credentials)
    private fun extractFtpRemotePath(path: String, credentials: NetworkCredentialsResolver.NetworkCredentials): String =
        pathUtils.extractFtpRemotePath(path, credentials)

    override suspend fun executeCopy(
        operation: FileOperation.Copy,
        progressCallback: ByteProgressCallback?
    ): FileOperationResult = withContext(Dispatchers.IO) {
        // S1813: the base declares this method's body as withContext(Dispatchers.IO); an override
        // replaces that body, so the confinement has to be restated here or it is silently lost.
        val destinationPath = operation.destination.path

        // Check auth for destination if it's cloud
        if (cloudPathParser.isCloudPath(destinationPath)) {
            val destInfo = cloudPathParser.parseCloudPath(destinationPath)
            if (destInfo != null) {
                checkAuthenticationRequired(destInfo)?.let { return@withContext it }
            }

            // Handle Upload (Any -> Cloud)
            val errors = mutableListOf<String>()
            val copiedPaths = mutableListOf<String>()
            var successCount = 0

            operation.sources.forEachIndexed { index, source ->
                val sourceType = getResourceType(source.path)
                val fileName = extractFileName(source.path, source.name)

                // Handle Cloud-to-Cloud copy separately
                val cloudFile = if (sourceType == ResourceType.CLOUD) {
                    copyCloudToCloud(source.path, destinationPath, operation.overwrite)
                } else {
                    uploadToCloudFromPath(
                        sourcePath = source.path,
                        fileName = fileName,
                        cloudPath = destinationPath,
                        sourceType = sourceType,
                        overwrite = operation.overwrite,
                        progressCallback = progressCallback
                    )
                }

                if (cloudFile != null) {
                    copiedPaths.add(cloudFile)
                    successCount++
                } else {
                    val error = "Failed to upload $fileName to cloud"
                    errors.add(error)
                }
            }

            return@withContext buildCopyResult(successCount, operation, copiedPaths, errors)
        }

        // Check auth for sources if any are cloud
        val firstSource = operation.sources.firstOrNull()
        if (firstSource != null && cloudPathParser.isCloudPath(firstSource.path)) {
            val sourceInfo = cloudPathParser.parseCloudPath(firstSource.path)
            if (sourceInfo != null) {
                checkAuthenticationRequired(sourceInfo)?.let { return@withContext it }
            }

            // Handle Download (Cloud -> Any)
            val errors = mutableListOf<String>()
            val copiedPaths = mutableListOf<String>()
            val skippedPaths = mutableListOf<String>()
            var successCount = 0

            operation.sources.forEachIndexed { index, source ->
                val fileName = extractFileName(source.path, source.name)
                // S0266: announce current file to progress UI before the blocking download starts.
                progressCallback?.onFileStarted(index + 1, fileName, operation.sources.size)

                val result = cloudDownloadUseCase.downloadToDestination(
                    cloudPath = source.path,
                    destPath = destinationPath,
                    fileName = fileName,
                    overwrite = operation.overwrite,
                    progressCallback = progressCallback
                )

                result.fold(
                    onSuccess = { writtenPath ->
                        copiedPaths.add(writtenPath)
                        successCount++
                    },
                    onFailure = { error -> recordDownloadFailure(error, fileName, skippedPaths, errors) }
                )
            }
            return@withContext buildCopyResult(
                successCount,
                operation,
                copiedPaths,
                errors,
                skippedPaths.size,
                skippedPaths
            )
        }

        return@withContext super.executeCopy(operation, progressCallback)
    }

    suspend fun executeCopy(operation: FileOperation.Copy): FileOperationResult {
        return executeCopy(operation, null)
    }

    override suspend fun executeMove(
        operation: FileOperation.Move,
        progressCallback: ByteProgressCallback?
    ): FileOperationResult = withContext(Dispatchers.IO) {
        // S1813: the base declares this method's body as withContext(Dispatchers.IO); an override
        // replaces that body, so the confinement has to be restated here or it is silently lost.
        val destinationPath = operation.destination.path

        // Check auth for destination if it's cloud
        if (cloudPathParser.isCloudPath(destinationPath)) {
            val destInfo = cloudPathParser.parseCloudPath(destinationPath)
            if (destInfo != null) {
                checkAuthenticationRequired(destInfo)?.let { return@withContext it }
            }

            // Handle Move to Cloud (Upload + Delete Source)

            // NO pre-flight check! Upload first, then delete.
            // Delete uses createDeleteRequest which auto-deletes after user grants permission.

            val errors = mutableListOf<String>()
            val movedPaths = mutableListOf<String>()
            val pendingDeletePaths = mutableListOf<String>()
            val pendingDeleteCopies = mutableListOf<String>()
            val resultMutex = Mutex()
            val successCount = AtomicInteger(0)

            // Collect files that need permission for batch delete after all uploads

            // One file's upload-plus-delete. The shared result lists and the success counter are
            // mutated under resultMutex because the multi-file local batch below runs this
            // concurrently behind a semaphore; the per-file order "upload succeeds before source
            // delete" lives inside this function and is untouched by that concurrency.
            suspend fun moveSourceToCloud(index: Int, source: File) {
                val sourceType = getResourceType(source.path)
                val fileName = extractFileName(source.path, source.name)

                // S0266: announce current file to progress UI before the blocking upload starts.
                progressCallback?.onFileStarted(index + 1, fileName, operation.sources.size)

                // 1. Upload/Copy to destination
                val cloudFile = if (sourceType == ResourceType.CLOUD) {
                    // Use moveCloudToCloud for native move (or copy+delete for cross-provider)
                    moveCloudToCloud(source.path, destinationPath, operation.overwrite)
                } else {
                    uploadToCloudFromPath(
                        sourcePath = source.path,
                        fileName = fileName,
                        cloudPath = destinationPath,
                        sourceType = sourceType,
                        overwrite = operation.overwrite,
                        progressCallback = progressCallback
                    )
                }

                if (cloudFile != null) {
                    // 2. Delete Source (only for non-CLOUD, as moveCloudToCloud handles it)
                    var countedAsMoved = false
                    val deleteSuccess = if (sourceType == ResourceType.CLOUD) {
                        // moveCloudToCloud already deleted source
                        countedAsMoved = true
                        true
                    } else {
                        try {
                            when (sourceType) {
                                ResourceType.LOCAL -> {
                                    if (source.path.startsWith("content:/")) {
                                        deleteWithSaf(source.path)
                                    } else {
                                        deleteFile(source.path).isSuccess
                                    }
                                }
                                else -> {
                                    val deleteResult = deleteFile(source.path)
                                    deleteResult.isSuccess
                                }
                            }
                        } catch (e: com.sza.fastmediasorter.domain.usecase.FileOperationUseCase.BatchDeletePermissionRequiredException) {
                            // File is already uploaded to cloud! Collect for batch delete after all uploads.
                            Timber.i("Cloud executeMove: File uploaded, permission needed for delete - $fileName")
                            resultMutex.withLock {
                                pendingDeletePaths.add(source.path)
                                pendingDeleteCopies.add(cloudFile)
                                movedPaths.add(cloudFile)
                                successCount.incrementAndGet()
                            }
                            countedAsMoved = true
                            true // Consider delete "pending"
                        }
                    }

                    resultMutex.withLock {
                        if (deleteSuccess && !pendingDeletePaths.contains(source.path)) {
                            movedPaths.add(cloudFile)
                            successCount.incrementAndGet()
                            countedAsMoved = true
                            Timber.i("Cloud executeMove: SUCCESS - moved $fileName")
                        } else if (!pendingDeletePaths.contains(source.path)) {
                            val error = "Uploaded $fileName but failed to delete source"
                            Timber.w("Cloud executeMove: PARTIAL - $error")
                            errors.add(error)
                            // Do NOT add to movedPaths or successCount
                            // File was copied but not moved (source still exists)
                        }
                    }
                    if (countedAsMoved) {
                        progressCallback?.onFileCompleted(source.length())
                    }
                } else {
                    val error = "Failed to upload $fileName to cloud"
                    resultMutex.withLock { errors.add(error) }
                }
            }

            // Cloud-to-cloud entries and single-file requests stay sequential; only a multi-file
            // batch of non-cloud sources uploads in parallel. Research 03: the provider client is
            // stateless per call, so a small bound is safe and the upload round trip - the whole
            // per-file cost in the captured slow move - overlaps between files.
            val hasCloudSource = operation.sources.any { getResourceType(it.path) == ResourceType.CLOUD }
            if (operation.sources.size < 2 || hasCloudSource) {
                operation.sources.forEachIndexed { index, source -> moveSourceToCloud(index, source) }
            } else {
                Timber.i(
                    "Cloud executeMove: moving %d files with upload concurrency %d",
                    operation.sources.size,
                    CLOUD_MOVE_UPLOAD_CONCURRENCY
                )
                val uploadSemaphore = Semaphore(CLOUD_MOVE_UPLOAD_CONCURRENCY)
                coroutineScope {
                    operation.sources.forEachIndexed { index, source ->
                        launch {
                            uploadSemaphore.withPermit { moveSourceToCloud(index, source) }
                        }
                    }
                }
            }

            // After all uploads complete, check if any files need permission for batch delete.
            // requestBatchDeletePermission uses MediaStore.createDeleteRequest (API 30+); skip on older devices.
            if (pendingDeletePaths.isNotEmpty() &&
                android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                Timber.i("Cloud executeMove: All ${pendingDeletePaths.size} files uploaded, requesting batch delete permission")
                requestBatchDeletePermission(pendingDeletePaths, pendingDeleteCopies)
            }

            return@withContext buildMoveResult(successCount.get(), operation, movedPaths, errors)
        }

        // Check auth for sources if any are cloud
        val firstSource = operation.sources.firstOrNull()
        if (firstSource != null && cloudPathParser.isCloudPath(firstSource.path)) {
            val sourceInfo = cloudPathParser.parseCloudPath(firstSource.path)
            if (sourceInfo != null) {
                checkAuthenticationRequired(sourceInfo)?.let { return@withContext it }
            }

            // Handle Move from Cloud (Download + Delete Cloud)
            val errors = mutableListOf<String>()
            val movedPaths = mutableListOf<String>()
            val skippedPaths = mutableListOf<String>()
            var successCount = 0

            operation.sources.forEachIndexed { index, source ->
                val fileName = extractFileName(source.path, source.name)
                // S0266: announce current file to progress UI before the blocking download starts.
                progressCallback?.onFileStarted(index + 1, fileName, operation.sources.size)

                // 1. Download
                val result = cloudDownloadUseCase.downloadToDestination(
                    cloudPath = source.path,
                    destPath = destinationPath,
                    fileName = fileName,
                    overwrite = operation.overwrite,
                    progressCallback = progressCallback
                )

                result.fold(
                    onSuccess = { writtenPath ->
                        if (deleteFromCloud(source.path)) {
                            movedPaths.add(writtenPath)
                            successCount++
                            Timber.i("Cloud executeMove: SUCCESS - moved $fileName")
                        } else {
                            errors.add("Downloaded $fileName but failed to delete from cloud")
                        }
                    },
                    onFailure = { error -> recordDownloadFailure(error, fileName, skippedPaths, errors) }
                )
            }
            return@withContext buildMoveResult(
                successCount,
                operation,
                movedPaths,
                errors,
                skippedPaths.size,
                skippedPaths
            )
        }

        return@withContext super.executeMove(operation, progressCallback)
    }

    suspend fun executeMove(operation: FileOperation.Move): FileOperationResult {
        return executeMove(operation, null)
    }

    private fun recordDownloadFailure(
        error: Throwable,
        fileName: String,
        skippedPaths: MutableList<String>,
        errors: MutableList<String>
    ) {
        if (error is FileExistsException) {
            skippedPaths.add(error.destinationPath)
        } else {
            errors.add("Failed to download $fileName from cloud")
        }
    }

    suspend fun executeRename(operation: FileOperation.Rename): FileOperationResult = withContext(Dispatchers.IO) {
        Timber.d("Cloud executeRename: Renaming ${operation.file.name} to ${operation.newName}")

        try {
            val cloudPath = operation.file.path

            if (!cloudPathParser.isCloudPath(cloudPath)) {
                Timber.e("Cloud executeRename: File is not cloud path: $cloudPath")
                return@withContext FileOperationResult.Failure("Not a cloud file: $cloudPath")
            }

            val pathInfo = cloudPathParser.parseCloudPath(cloudPath)
            if (pathInfo == null) {
                Timber.e("Cloud executeRename: Failed to parse cloud path: $cloudPath")
                return@withContext FileOperationResult.Failure("Invalid cloud path: $cloudPath")
            }

            val result = cloudAuthHelper.executeWithAutoReauth(pathInfo) { client ->
                // Check if file with new name already exists
                when (val existsResult = client.fileExists(operation.newName, pathInfo.folderId ?: "root")) {
                    // S5196: a check the provider did not answer refuses the rename, like a taken name.
                    is CloudResult.Error -> existsResult
                    is CloudResult.Success -> if (existsResult.data) {
                        val error = "File with name '${operation.newName}' already exists"
                        Timber.w("Cloud executeRename: SKIPPED - $error")
                        CloudResult.Error(error)
                    } else {
                        client.renameFile(pathInfo.fileId, operation.newName)
                    }
                }
            }

            when (result) {
                is CloudResult.Success -> {
                    val newPath = CloudLocations.format(pathInfo.provider, pathInfo.accountKey, result.data.path)
                    Timber.i("Cloud executeRename: SUCCESS - renamed to $newPath")
                    FileOperationResult.Success(1, operation, listOf(newPath))
                }
                is CloudResult.Error -> {
                    val error = "${operation.file.name}\n  New name: ${operation.newName}\n  Error: ${result.message}"
                    Timber.e("Cloud executeRename: FAILED - $error")
                    FileOperationResult.Failure(error)
                }
                null -> {
                    val error = "${operation.file.name}\n  New name: ${operation.newName}\n  Error: Re-authentication failed or cancelled"
                    Timber.e("Cloud executeRename: FAILED - $error")
                    FileOperationResult.Failure(error)
                }
            }
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            val error = "${operation.file.name}\n  New name: ${operation.newName}\n  Error: ${e.javaClass.simpleName} - ${e.message}"
            Timber.e(e, "Cloud executeRename: EXCEPTION - $error")
            FileOperationResult.Failure(error)
        }
    }

    override suspend fun executeDelete(operation: FileOperation.Delete): FileOperationResult = withContext(Dispatchers.IO) {
        val errors = mutableListOf<String>()
        val deletedPaths = mutableListOf<String>()
        var successCount = 0

        // Cloud services use native trash, no need for manual .trash folder
        operation.files.forEach { file ->
            try {
                val filePath = file.path
                val isCloud = cloudPathParser.isCloudPath(filePath)

                if (isCloud) {
                    val info = cloudPathParser.parseCloudPath(filePath)
                    if (info != null) {
                        checkAuthenticationRequired(info)?.let { return@withContext it }
                    }
                    if (deleteFromCloud(filePath)) {
                        deletedPaths.add(filePath)
                        successCount++
                        Timber.d("Cloud delete: deleted ${file.name}")
                    } else {
                        errors.add("Failed to delete ${file.name} from cloud")
                    }
                } else {
                    errors.add("Invalid operation: file is local")
                }
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.e(e, "Failed to delete ${file.name}")
                errors.add("Delete error for ${file.name}: ${e.message}")
            }
        }

        return@withContext when {
            successCount == operation.files.size -> FileOperationResult.Success(successCount, operation, deletedPaths)
            successCount > 0 -> FileOperationResult.PartialSuccess(successCount, errors.size, errors)
            else -> {
                val errorMessage = errors.joinToString("; ")
                FileOperationResult.Failure(
                    error = "All delete operations failed: $errorMessage",
                    errorRes = R.string.all_delete_operations_failed,
                    formatArgs = listOf(errorMessage)
                )
            }
        }
    }

    /**
     * S0266/S2283: public wrapper for cloud downloads. Callers (e.g. BrowseApkInstallHandlerImpl)
     * can optionally pass a progressCallback for progress dialog updates.
     */
    suspend fun downloadFromCloudToPublic(
        cloudPath: String,
        destPath: String,
        fileName: String,
        progressCallback: ByteProgressCallback? = null,
        overwrite: Boolean = false
    ): Boolean = cloudDownloadUseCase.downloadToPublic(
        cloudPath = cloudPath,
        destPath = destPath,
        fileName = fileName,
        overwrite = overwrite,
        progressCallback = progressCallback,
    )

    /** Universal any->cloud upload via temp file (OOM-safe). [sourcePath] may be local, smb://, sftp://, ftp://. */
    private suspend fun uploadToCloudFromPath(
        sourcePath: String,
        fileName: String,
        cloudPath: String,
        sourceType: ResourceType,
        overwrite: Boolean = false,
        progressCallback: ByteProgressCallback? = null
    ): String? {
        val normalizedSourcePath = normalizeNetworkPath(sourcePath)
        Timber.d(
            "uploadToCloudFromPath: START - source=$normalizedSourcePath, file=$fileName, cloud=$cloudPath"
        )

        val pathInfo = cloudPathParser.parseCloudPath(cloudPath)
        val resolved = pathInfo?.let {
            resolveUploadSourceFile(normalizedSourcePath, sourceType, progressCallback)
        }
        val uploadSource = resolved?.first
        val tempFile = if (resolved?.second == true) uploadSource else null

        return try {
            if (pathInfo == null || uploadSource == null) {
                Timber.e("uploadToCloudFromPath: Failed to resolve path or source for $normalizedSourcePath")
                null
            } else {
                performCloudUploadWithRetry(uploadSource, fileName, pathInfo, overwrite, progressCallback)
            }
        } finally {
            tempFile?.delete()
        }
    }

    private suspend fun resolveUploadSourceFile(
        normalizedSourcePath: String,
        sourceType: ResourceType,
        progressCallback: ByteProgressCallback?
    ): Pair<File, Boolean>? {
        val isSafUri = normalizedSourcePath.startsWith("content:/") || normalizedSourcePath.startsWith("content://")
        val tempFile = if (sourceType != ResourceType.LOCAL || isSafUri) {
            File.createTempFile("cloud_upload_", ".tmp", context.cacheDir)
        } else {
            null
        }
        val sourceFile = try {
            when (sourceType) {
                ResourceType.LOCAL -> resolveLocalUploadSource(normalizedSourcePath, isSafUri, tempFile)
                ResourceType.SMB -> tempFile?.let { downloadSmbToTemp(normalizedSourcePath, it, progressCallback) }
                ResourceType.SFTP -> tempFile?.let { downloadSftpToTemp(normalizedSourcePath, it, progressCallback) }
                ResourceType.FTP -> tempFile?.let { downloadFtpToTemp(normalizedSourcePath, it, progressCallback) }
                ResourceType.CLOUD -> {
                    Timber.e("uploadToCloudFromPath: Cannot upload cloud to cloud, use copyCloudToCloud")
                    null
                }
                ResourceType.WEAR_WATCH ->
                    throw IllegalArgumentException("Cannot upload from a paired watch source: $sourceType")
                ResourceType.HTTP_STREAM, ResourceType.RTSP_STREAM ->
                    throw IllegalArgumentException("Cannot upload from an internet stream source: $sourceType")
            }
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "uploadToCloudFromPath: Exception during read from $sourceType: ${e.message}")
            null
        }
        if (sourceFile == null) tempFile?.delete()
        return sourceFile?.let { it to (tempFile != null) }
    }

    private fun resolveLocalUploadSource(
        normalizedSourcePath: String,
        isSafUri: Boolean,
        tempFile: File?
    ): File? = if (!isSafUri || tempFile == null) {
        val localFile = File(normalizedSourcePath)
        if (!localFile.exists()) {
            Timber.e("uploadToCloudFromPath: Local file does not exist: ${localFile.absolutePath}")
            null
        } else {
            localFile
        }
    } else {
        copySafToTemp(normalizedSourcePath, tempFile)
    }

    private fun copySafToTemp(normalizedSourcePath: String, tempFile: File): File? {
        val normalizedPath = if (!normalizedSourcePath.startsWith("content://")) {
            normalizedSourcePath.replaceFirst("content:/", "content://")
        } else {
            normalizedSourcePath
        }
        val uri = Uri.parse(normalizedPath)
        val docFile = DocumentFile.fromSingleUri(context, uri)
        val input = if (docFile != null && docFile.exists()) {
            context.contentResolver.openInputStream(uri)
        } else {
            null
        }
        return if (input == null) {
            Timber.e("uploadToCloudFromPath: Failed to read SAF file: $normalizedPath")
            null
        } else {
            input.use { stream -> tempFile.outputStream().use { out -> stream.copyTo(out) } }
            tempFile
        }
    }

    private suspend fun downloadSmbToTemp(
        normalizedSourcePath: String,
        tempFile: File,
        progressCallback: ByteProgressCallback?
    ): File? {
        val credentials = networkCredentialsResolver.getCredentials(normalizedSourcePath)
        if (credentials == null) {
            Timber.e("uploadToCloudFromPath: No credentials for SMB path $normalizedSourcePath")
            return null
        }
        val remotePath = networkCredentialsResolver.extractSmbRemotePath(normalizedSourcePath)
        val result = tempFile.outputStream().use { out ->
            smbClient.downloadFile(
                networkCredentialsResolver.run { credentials.toSmbConnectionInfo() },
                remotePath,
                out,
                0L,
                progressCallback
            )
        }
        return when (result) {
            is SmbResult.Success -> tempFile
            is SmbResult.Error -> {
                Timber.e("uploadToCloudFromPath: SMB download failed - ${result.message}")
                null
            }
        }
    }

    private suspend fun downloadSftpToTemp(
        normalizedSourcePath: String,
        tempFile: File,
        progressCallback: ByteProgressCallback?
    ): File? {
        val credentials = networkCredentialsResolver.getCredentials(normalizedSourcePath)
        if (credentials == null) {
            Timber.e("uploadToCloudFromPath: No credentials for SFTP path $normalizedSourcePath")
            return null
        }
        val remotePath = extractSftpRemotePath(normalizedSourcePath, credentials)
        val result = tempFile.outputStream().use { out ->
            sftpClient.downloadFile(
                networkCredentialsResolver.run { credentials.toSftpConnectionInfo() },
                remotePath,
                out,
                0L,
                progressCallback
            )
        }
        return if (result.isSuccess) {
            tempFile
        } else {
            Timber.e("uploadToCloudFromPath: SFTP download failed - ${result.exceptionOrNull()?.message}")
            null
        }
    }

    private suspend fun downloadFtpToTemp(
        normalizedSourcePath: String,
        tempFile: File,
        progressCallback: ByteProgressCallback?
    ): File? {
        val credentials = networkCredentialsResolver.getCredentials(normalizedSourcePath)
        val connectedCredentials = if (credentials == null) {
            Timber.e("uploadToCloudFromPath: No credentials for FTP path $normalizedSourcePath")
            null
        } else {
            val connectResult = ftpClient.connect(
                host = credentials.server,
                port = credentials.port,
                username = credentials.username,
                password = credentials.password
            )
            if (connectResult.isFailure) {
                Timber.e("uploadToCloudFromPath: FTP connection failed - ${connectResult.exceptionOrNull()?.message}")
                null
            } else {
                credentials
            }
        }
        return if (connectedCredentials == null) {
            null
        } else {
            try {
                val remotePath = extractFtpRemotePath(normalizedSourcePath, connectedCredentials)
                val result = tempFile.outputStream().use { out ->
                    ftpClient.downloadFile(remotePath, out, 0L, progressCallback)
                }
                if (result.isSuccess) {
                    tempFile
                } else {
                    Timber.e("uploadToCloudFromPath: FTP download failed - ${result.exceptionOrNull()?.message}")
                    null
                }
            } finally {
                ftpClient.disconnect()
            }
        }
    }

    private suspend fun performCloudUploadWithRetry(
        uploadSource: File,
        fileName: String,
        pathInfo: CloudPathParser.CloudPathInfo,
        overwrite: Boolean,
        progressCallback: ByteProgressCallback?
    ): String? {
        val mimeType = getMimeType(fileName)
        var result: CloudResult<CloudFile>? = null
        for (attempt in 1..UPLOAD_MAX_ATTEMPTS) {
            result = cloudAuthHelper.executeWithAutoReauth(pathInfo) { client ->
                val resourceKey = "cloud://" + CloudLocations.authorityOf(pathInfo.provider.name, pathInfo.accountKey)
                val bufferSize = ConnectionThrottleManager.getRecommendedBufferSize(resourceKey)
                java.io.BufferedInputStream(FileInputStream(uploadSource), bufferSize).use { inputStream ->
                    // The adapter's scope waits for every in-flight progress emission before the
                    // stream closes, so a reauth retry never races a pending update.
                    coroutineScope {
                        client.uploadFile(
                            inputStream = inputStream,
                            fileName = fileName,
                            mimeType = mimeType,
                            parentFolderId = pathInfo.folderId,
                            fileSize = uploadSource.length(),
                            overwrite = overwrite,
                            progressCallback = adaptCloudProgress(progressCallback, this)
                        )
                    }
                }
            }
            if (!isRetriableUploadFailure(result) || attempt == UPLOAD_MAX_ATTEMPTS) break
            Timber.w("uploadToCloudFromPath: attempt $attempt/$UPLOAD_MAX_ATTEMPTS failed for $fileName, retrying")
            delay(UPLOAD_RETRY_DELAYS_MS[attempt - 1])
        }
        return when (result) {
            is CloudResult.Success -> {
                Timber.i("uploadToCloudFromPath: SUCCESS - uploaded $fileName, cloud path=${result.data.path}")
                CloudLocations.format(pathInfo.provider, pathInfo.accountKey, result.data.path)
            }
            is CloudResult.Error -> {
                Timber.e("uploadToCloudFromPath: FAILED - ${result.message}")
                null
            }
            null -> {
                Timber.e("uploadToCloudFromPath: Re-authentication failed or cancelled")
                null
            }
        }
    }

    /**
     * S1361: only a transport-level failure earns another attempt. An auth, quota or validation error
     * repeats identically and would just stall the batch for the retry delays; the clients surface
     * those as an error with no cause, while a network failure carries its [IOException].
     */
    private fun isRetriableUploadFailure(result: CloudResult<CloudFile>?): Boolean =
        (result as? CloudResult.Error)?.cause is IOException

    /** Upload local [localFile] to cloud at [cloudPath]. */
    private suspend fun uploadToCloud(
        localFile: File,
        cloudPath: String,
        @Suppress("UNUSED_PARAMETER") progressCallback: ByteProgressCallback? = null
    ): String? {
        Timber.d("uploadToCloud: ${localFile.absolutePath} → $cloudPath")

        if (!localFile.exists()) {
            Timber.e("uploadToCloud: Local file does not exist: ${localFile.absolutePath}")
            return null
        }

        val fileSize = localFile.length()

        val pathInfo = cloudPathParser.parseCloudPath(cloudPath)
        if (pathInfo == null) {
            Timber.e("uploadToCloud: Failed to parse cloud path: $cloudPath")
            return null
        }

        val mimeType = getMimeType(localFile.name)

        // S1361: the stream is opened inside the lambda because executeWithAutoReauth re-invokes it
        // after a token refresh, and a stream opened outside is already exhausted by then.
        val result = cloudAuthHelper.executeWithAutoReauth(pathInfo) { client ->
            localFile.inputStream().use { inputStream ->
                client.uploadFile(inputStream, localFile.name, mimeType, pathInfo.folderId, fileSize, null)
            }
        }

        return when (result) {
            is CloudResult.Success -> {
                Timber.i("uploadToCloud: SUCCESS - uploaded ${localFile.name}")
                CloudLocations.format(pathInfo.provider, pathInfo.accountKey, result.data.path)
            }
            is CloudResult.Error -> {
                Timber.e("uploadToCloud: FAILED - ${result.message}")
                null
            }
            null -> {
                Timber.e("uploadToCloud: Re-authentication failed or cancelled")
                null
            }
        }
    }

    /** Replaces the content of the existing file at [cloudPath] with [source], in the account of the path. */
    suspend fun overwriteFile(cloudPath: String, source: File, fileName: String): Boolean {
        val pathInfo = cloudPathParser.parseCloudPath(cloudPath)
        if (pathInfo == null) {
            Timber.e("overwriteFile: Failed to parse cloud path: $cloudPath")
            return false
        }
        // From the display name: a flat path ends in an id, which carries no extension.
        val mimeType = getMimeType(fileName)
        // Opened inside the lambda: a re-auth retry needs an unread stream.
        val result = cloudAuthHelper.executeWithAutoReauth(pathInfo) { client ->
            source.inputStream().use { client.updateFileContent(pathInfo.fileId, it, mimeType, source.length()) }
        }
        if (result !is CloudResult.Success) {
            val reason = (result as? CloudResult.Error)?.message ?: "no signed-in account"
            Timber.e("overwriteFile: FAILED - $reason")
        }
        return result is CloudResult.Success
    }

    /** Writes the file at [cloudPath] into [target], in the account of the path. */
    @Throws(IOException::class)
    suspend fun downloadForRead(cloudPath: String, target: File) {
        val pathInfo = cloudPathParser.parseCloudPath(cloudPath)
            ?: throw IOException("Cloud Download failed: unreadable path $cloudPath")
        // Opened inside the lambda: a re-auth retry must start from an empty file.
        val result = cloudAuthHelper.executeWithAutoReauth(pathInfo) { client ->
            target.outputStream().use { client.downloadFile(pathInfo.fileId, it, null) }
        }
        if (result !is CloudResult.Success) {
            val reason = (result as? CloudResult.Error)?.message ?: "no signed-in account"
            throw IOException("Cloud Download failed: $reason")
        }
    }

    private suspend fun deleteFromCloud(cloudPath: String): Boolean =
        cloudToCloud.deleteFromCloud(cloudPath)

    private suspend fun copyCloudToCloud(
        sourcePath: String,
        destPath: String,
        overwrite: Boolean = false
    ): String? = cloudToCloud.copyCloudToCloud(sourcePath, destPath, overwrite)

    private suspend fun moveCloudToCloud(
        sourcePath: String,
        destPath: String,
        overwrite: Boolean = false
    ): String? = cloudToCloud.moveCloudToCloud(sourcePath, destPath, overwrite)

    /**
     * Returns AuthenticationRequired result when the account [info] runs in needs a sign-in; null
     * otherwise. FMSAND-5674: the check is made for that account, not for the provider's live one.
     */
    internal suspend fun checkAuthenticationRequired(info: CloudPathParser.CloudPathInfo): FileOperationResult? =
        if (cloudAuthHelper.getCloudClient(info) != null) {
            null
        } else {
            val providerName = info.provider.name.lowercase().replaceFirstChar { it.uppercase() }
            FileOperationResult.AuthenticationRequired(
                provider = providerName,
                message = context.getString(R.string.cloud_auth_required, providerName)
            )
        }

    private fun getMimeType(fileName: String): String = CloudFileOperationPathUtils.getMimeType(fileName)
}
