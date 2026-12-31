package com.sza.fastmediasorter.data.transfer

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.core.util.rethrowIfRecoverableSecurity
import com.sza.fastmediasorter.data.network.exceptions.LocalNetworkPermissionDeniedException
import com.sza.fastmediasorter.data.network.exceptions.NetworkPeerUnreachableException
import com.sza.fastmediasorter.data.network.exceptions.NetworkTimeoutException
import com.sza.fastmediasorter.data.network.exceptions.PinRefusedFinder
import com.sza.fastmediasorter.data.transfer.strategy.newWriteRefusal
import com.sza.fastmediasorter.data.transfer.trash.TrashFolderContract
import com.sza.fastmediasorter.domain.transfer.DateNotPreservedReason
import com.sza.fastmediasorter.domain.transfer.FileOperationError
import com.sza.fastmediasorter.domain.transfer.TransferDateCaveatCollector
import com.sza.fastmediasorter.domain.usecase.ByteProgressCallback
import com.sza.fastmediasorter.domain.usecase.FileOperation
import com.sza.fastmediasorter.domain.usecase.FileOperationResult
import com.sza.fastmediasorter.domain.usecase.FileOperationUseCase.BatchDeletePermissionRequiredException
import com.sza.fastmediasorter.domain.usecase.combined
import com.sza.fastmediasorter.util.image.MediaStoreWriteConsent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * Base class for file operation handlers. Provides protocol-agnostic copy/move/delete loops,
 * error aggregation, result building, and SAF/MediaStore utilities. Subclasses supply strategies.
 */
abstract class BaseFileOperationHandler(
    protected val context: Context
) {
    private val systemTrash by lazy { SystemTrashDelete(context) }

    protected abstract fun getStrategies(): List<FileOperationStrategy>
    protected fun getStrategyForPath(path: String): FileOperationStrategy? = getStrategies().firstOrNull {
        it.supportsProtocol(path)
    }

    // S1813: executeCopy, executeMove and executeDelete each confine to Dispatchers.IO in their
    // OWN body, which an override replaces wholesale - inheriting the declaration does not
    // inherit the confinement. Five overrides had lost it before this comment existed. An
    // override either restates withContext(Dispatchers.IO) or delegates to super.
    open suspend fun executeCopy(
        operation: FileOperation.Copy,
        progressCallback: ByteProgressCallback? = null
    ): FileOperationResult {
        val dateCaveats = TransferDateCaveatCollector()
        return withContext(Dispatchers.IO + dateCaveats) {
            val destinationPath = getSafePath(operation.destination)
            val batch = BatchTransferTracker(unreachableHosts = mutableMapOf())
            val iterator = operation.sources.iterator()
            var index = 0

            while (iterator.hasNext() && !batch.stopOnPinRefusal) {
                val source = iterator.next()
                val currentIndex = index++
                progressCallback?.onFileStarted(currentIndex + 1, source.name, operation.sources.size)
                val sourcePath = getSafePath(source)
                val destPath = joinPath(destinationPath, extractFileName(sourcePath, source.name))
                val blockedReason = unreachableReasonFor(batch.unreachableHosts, sourcePath, destPath)
                if (blockedReason != null) {
                    batch.errors.add(
                        FileOperationError.formatTransferError(source.name, sourcePath, destPath, blockedReason)
                    )
                } else {
                    try {
                        copyFile(sourcePath, destPath, operation.overwrite, progressCallback).fold(
                            onSuccess = { resultPath ->
                                batch.completedPaths.add(resultPath)
                                batch.successCount++
                            },
                            onFailure = { error ->
                                recordTransferFailure(
                                    context,
                                    batch,
                                    error,
                                    operation.overwrite,
                                    R.string.error_file_exists_copy,
                                    TransferErrorSite(source.name, sourcePath, destPath)
                                )
                            }
                        )
                    } catch (e: Exception) {
                        e.rethrowIfCancellation()
                        recordTransferFailure(
                            context,
                            batch,
                            e,
                            operation.overwrite,
                            R.string.error_file_exists_copy,
                            TransferErrorSite(source.name, sourcePath, destPath),
                            FileOperationError.extractErrorMessage(e)
                        )
                    }
                }
            }

            return@withContext buildCopyResult(
                batch.successCount,
                operation,
                batch.completedPaths,
                batch.errors,
                batch.skippedCount,
                batch.skippedPaths,
                batch.firstThrowable,
                dateCaveats.snapshot()
            )
        }
    }

    open suspend fun executeMove(
        operation: FileOperation.Move,
        progressCallback: ByteProgressCallback? = null
    ): FileOperationResult {
        val dateCaveats = TransferDateCaveatCollector()
        return withContext(Dispatchers.IO + dateCaveats) {
            val destinationPath = getSafePath(operation.destination)
            val batch = BatchTransferTracker(unreachableHosts = mutableMapOf())
            val iterator = operation.sources.iterator()
            var index = 0

            while (iterator.hasNext() && !batch.stopOnPinRefusal) {
                val source = iterator.next()
                val currentIndex = index++
                progressCallback?.onFileStarted(currentIndex + 1, source.name, operation.sources.size)
                val sourcePath = getSafePath(source)
                val destPath = joinPath(destinationPath, extractFileName(sourcePath, source.name))
                val blockedReason = unreachableReasonFor(batch.unreachableHosts, sourcePath, destPath)
                if (blockedReason != null) {
                    batch.errors.add(
                        FileOperationError.formatTransferError(source.name, sourcePath, destPath, blockedReason)
                    )
                } else {
                    try {
                        moveFile(sourcePath, destPath, operation.overwrite, progressCallback).fold(
                            onSuccess = { resultPath ->
                                batch.completedPaths.add(resultPath)
                                batch.successCount++
                            },
                            onFailure = { error ->
                                recordTransferFailure(
                                    context,
                                    batch,
                                    error,
                                    operation.overwrite,
                                    R.string.error_file_exists_move,
                                    TransferErrorSite(source.name, sourcePath, destPath)
                                )
                            }
                        )
                    } catch (e: Exception) {
                        e.rethrowIfCancellation()
                        recordTransferFailure(
                            context,
                            batch,
                            e,
                            operation.overwrite,
                            R.string.error_file_exists_move,
                            TransferErrorSite(source.name, sourcePath, destPath),
                            FileOperationError.extractErrorMessage(e)
                        )
                    }
                }
            }

            return@withContext buildMoveResult(
                batch.successCount,
                operation,
                batch.completedPaths,
                batch.errors,
                batch.skippedCount,
                batch.skippedPaths,
                batch.firstThrowable,
                dateCaveats.snapshot()
            )
        }
    }

    open suspend fun executeDelete(
        operation: FileOperation.Delete
    ): FileOperationResult = withContext(Dispatchers.IO) {
        val errors = mutableListOf<String>()
        val deletedPaths = mutableListOf<String>()
        val trashedPaths = mutableListOf<String>()
        val softDeleteFallbackPaths = mutableListOf<String>()
        val systemTrashPaths = mutableListOf<String>()
        var successCount = 0
        val unreachableHosts = mutableMapOf<String, String>()

        if (operation.softDelete) systemTrash.requireConsent(operation.files.map { getSafePath(it) })

        // A document-tree file is trashed by its provider inside its own folder; cutting its URI string
        // for a parent, as the loop below does, yields no document (S5317).
        val (treeTrashFiles, parentGroupedFiles) = if (operation.softDelete) {
            operation.files.partition { getStrategyForPath(getSafePath(it)) is TreeTrashOperations }
        } else {
            emptyList<File>() to operation.files
        }
        val treeTrashTimestamp = System.currentTimeMillis()
        treeTrashFiles.forEach { file ->
            val path = getSafePath(file)
            val strategy = getStrategyForPath(path) as TreeTrashOperations
            val outcome = trashInTree(strategy, path, treeTrashTimestamp) { deleteFile(it) }
            when (outcome) {
                TreeTrashResult.Trashed -> trashedPaths.add(path)
                TreeTrashResult.FellBack -> {
                    deletedPaths.add(path)
                    softDeleteFallbackPaths.add(path)
                }
                is TreeTrashResult.Failed -> errors.add("Failed to trash ${file.name}: ${outcome.message}")
            }
            if (outcome !is TreeTrashResult.Failed) successCount++
        }

        // Files Android must be asked about are collected, so that one question names all of them.
        val awaitingConsent = mutableListOf<BatchDeletePermissionRequiredException>()
        val filesByParent = parentGroupedFiles.groupBy { file ->
            val safePath = getSafePath(file)
            if (safePath.contains("/")) safePath.substringBeforeLast('/') else ""
        }

        filesByParent.forEach { (parentPath, files) ->
            if (parentPath.isEmpty()) {
                files.forEach { file ->
                    if (deleteFile(getSafePath(file)).isSuccess) {
                        deletedPaths.add(getSafePath(file))
                        successCount++
                    } else {
                        errors.add("Failed to delete ${file.name}")
                    }
                }
                return@forEach
            }
            val blockedParentReason = unreachableReasonFor(unreachableHosts, parentPath)
            if (blockedParentReason != null) {
                files.forEach { file -> errors.add("Failed to delete ${file.name}: $blockedParentReason") }
                return@forEach
            }

            var trashFolderCreated = false
            var currentTrashPath: String? = null
            var trashSetupError: String? = null

            if (operation.softDelete) {
                try {
                    val timestamp = System.currentTimeMillis()
                    val batchTrash = TrashFolderContract.buildSnapshotPath(parentPath, timestamp)
                    val strategy = getStrategyForPath(parentPath)
                    if (strategy != null) {
                        if (strategy.createDirectory(batchTrash).isSuccess) {
                            currentTrashPath = batchTrash
                            val fileNames = files.map { extractFileName(getSafePath(it), it.name) }
                            val metadata = com.sza.fastmediasorter.data.model.TrashMetadata(
                                originalPath = parentPath,
                                resourceId = 0,
                                resourceType = strategy.getProtocolName(),
                                deletedFiles = fileNames,
                                deletionTimestamp = timestamp,
                                isDirectory = files.size == 1 && files.first().isDirectory
                            )
                            val metadataPath = "$batchTrash/metadata.json"
                            if (strategy.writeFile(metadataPath, metadata.toJson()).isSuccess) {
                                trashFolderCreated = true
                            } else {
                                trashSetupError = "Failed to write metadata for $parentPath"
                                discardEmptyTrashSnapshot(strategy, batchTrash, parentPath)
                            }
                        } else {
                            trashSetupError = "Failed to create trash folder $batchTrash"
                        }
                    }
                } catch (e: Exception) {
                    e.rethrowIfCancellation()
                    Timber.e(e, "executeDelete: Error preparing soft delete for $parentPath")
                    trashSetupError = "Soft delete setup failed: ${e.message}"
                }
            }
            // Scoped storage refuses a .trash beside media; where Android's trash takes the file that is no error.
            trashSetupError?.takeUnless { MediaStoreWriteConsent.usesSystemTrash(parentPath) }?.let(errors::add)

            var stopBatchOnPinRefusal = false
            val fileIter = files.iterator()
            while (fileIter.hasNext() && !stopBatchOnPinRefusal) {
                val file = fileIter.next()
                val filePath = getSafePath(file)
                val fileName = extractFileName(filePath, file.name)
                val blockedReason = unreachableReasonFor(unreachableHosts, filePath)
                if (blockedReason != null) {
                    errors.add("Failed to delete ${file.name}: $blockedReason")
                } else {
                    try {
                        val trashFolder = currentTrashPath.takeIf { trashFolderCreated }
                        val (removal, result) = systemTrash.remove(
                            filePath = filePath,
                            softDelete = operation.softDelete,
                            intoOurTrash = trashFolder?.let { folder ->
                                suspend { moveToTrash(filePath, "$folder/$fileName", fileName) }
                            },
                            forGood = { deleteFile(filePath) },
                        )
                        result.fold(
                            onSuccess = {
                                when (removal) {
                                    Removal.OUR_TRASH -> trashedPaths.add(filePath)
                                    Removal.SYSTEM_TRASH -> systemTrashPaths.add(filePath)
                                    Removal.FOR_GOOD -> {
                                        deletedPaths.add(filePath)
                                        if (operation.softDelete) softDeleteFallbackPaths.add(filePath)
                                    }
                                }
                                successCount++
                            },
                            onFailure = { error ->
                                // The local strategy returns the API 29 consent request as a failed result.
                                error.rethrowIfRecoverableSecurity()
                                if (PinRefusedFinder.find(error) != null) {
                                    stopBatchOnPinRefusal = true
                                } else {
                                    noteIfHostUnreachable(unreachableHosts, error, filePath)
                                }
                                val action = if (operation.softDelete) "trash" else "delete"
                                errors.add("Failed to $action ${file.name}: ${error.message}")
                            }
                        )
                    } catch (e: BatchDeletePermissionRequiredException) {
                        // Thrown on after the loop: counted as a per-file error here it would never reach the
                        // consent dialog and the delete would just fail.
                        awaitingConsent.add(e)
                    } catch (e: Exception) {
                        e.rethrowIfCancellation()
                        e.rethrowIfRecoverableSecurity()
                        if (PinRefusedFinder.find(e) != null) {
                            stopBatchOnPinRefusal = true
                        } else {
                            noteIfHostUnreachable(unreachableHosts, e, filePath)
                        }
                        Timber.e(e, "executeDelete: Exception deleting ${file.name}")
                        errors.add("Exception deleting ${file.name}: ${e.message}")
                    }
                }
            }
        }

        if (awaitingConsent.isNotEmpty()) throw awaitingConsent.combined(context)
        val keptPaths = trashedPaths + systemTrashPaths
        val resultPaths = if (operation.softDelete && keptPaths.isNotEmpty()) keptPaths else deletedPaths
        return@withContext buildDeleteResult(
            successCount,
            operation,
            resultPaths,
            errors,
            softDeleteFallbackPaths,
            systemTrashPaths,
        )
    }

    // A snapshot whose metadata could not be written never receives files, and leaving it makes an
    // empty ".trash" appear next to the user's media. Best effort: the delete result must not change.
    private suspend fun discardEmptyTrashSnapshot(
        strategy: FileOperationStrategy,
        snapshotPath: String,
        parentPath: String
    ) {
        try {
            strategy.deleteFile(snapshotPath)
            val container = TrashFolderContract.buildContainerPath(parentPath)
            if (strategy.listFiles(container).getOrNull()?.isEmpty() == true) {
                strategy.deleteFile(container)
            }
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.w(e, "executeDelete: could not discard empty trash snapshot $snapshotPath")
        }
    }

    protected open suspend fun copyFile(sourcePath: String, destPath: String, overwrite: Boolean, progressCallback: ByteProgressCallback?): Result<String> {
        val sourceStrategy = getStrategyForPath(sourcePath)
        val destStrategy = getStrategyForPath(destPath)
        if (sourceStrategy != null && destStrategy != null && sourceStrategy != destStrategy) {
            return copyCrossProtocol(sourcePath, destPath, sourceStrategy, destStrategy, overwrite, progressCallback)
        }
        val strategy = sourceStrategy ?: destStrategy
            ?: return Result.failure(IllegalArgumentException("No strategy found for paths: $sourcePath -> $destPath"))
        return strategy.copyFile(sourcePath, destPath, overwrite, progressCallback)
    }

    private suspend fun copyCrossProtocol(sourcePath: String, destPath: String, sourceStrategy: FileOperationStrategy, destStrategy: FileOperationStrategy, overwrite: Boolean, progressCallback: ByteProgressCallback?): Result<String> {
        if (!overwrite) {
            newWriteRefusal(destStrategy.exists(destPath), destPath)?.let { return Result.failure(it) }
        }
        val fileName = extractFileName(sourcePath, sourcePath.substringAfterLast('/'))
        val tempFile = File(context.cacheDir, "transfer_${System.currentTimeMillis()}_$fileName")
        try {
            val downloadResult = sourceStrategy.copyFile(sourcePath, tempFile.absolutePath, true, progressCallback)
            // The cause is threaded so a typed SFTP host-key mismatch stays recognisable behind the wrapper (S4037).
            if (downloadResult.isFailure) {
                return Result.failure(
                    Exception(
                        "Download failed: ${downloadResult.exceptionOrNull()?.message}",
                        downloadResult.exceptionOrNull()
                    )
                )
            }
            val uploadResult = destStrategy.copyFile(tempFile.absolutePath, destPath, overwrite, progressCallback)
            return if (uploadResult.isSuccess) {
                Result.success(destPath)
            } else {
                Result.failure(
                    Exception(
                        "Upload failed: ${uploadResult.exceptionOrNull()?.message}",
                        uploadResult.exceptionOrNull()
                    )
                )
            }
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "copyCrossProtocol: Failed")
            return Result.failure(e)
        } finally {
            tempFile.delete()
        }
    }

    protected open suspend fun moveFile(sourcePath: String, destPath: String, overwrite: Boolean, progressCallback: ByteProgressCallback?): Result<String> {
        val copyResult = copyFile(sourcePath, destPath, overwrite, progressCallback)
        if (copyResult.isFailure) return copyResult
        val deleteResult = deleteFile(sourcePath)
        return if (deleteResult.isSuccess) {
            copyResult
        } else {
            Result.failure(
                Exception("File copied but failed to delete source: ${deleteResult.exceptionOrNull()?.message}")
            )
        }
    }

    open suspend fun deleteFile(filePath: String): Result<Unit> {
        val strategy = getStrategyForPath(filePath)
            ?: return Result.failure(IllegalArgumentException("No strategy found for path: $filePath"))
        return strategy.deleteFile(filePath)
    }

    protected open suspend fun moveToTrash(sourcePath: String, trashPath: String, fileName: String): Result<Unit> {
        val strategy = getStrategyForPath(sourcePath)
            ?: return Result.failure(IllegalArgumentException("No strategy found for path: $sourcePath"))
        return strategy.moveFile(sourcePath, trashPath)
    }

    protected fun joinPath(basePath: String, component: String): String =
        "${basePath.trimEnd('/')}/${component.trimStart('/')}"

    protected fun extractFileName(path: String, fallbackName: String): String {
        return when {
            // S0266: fallbackName is the displayName when caller passed a CloudFileHandle; raw cloud:// URIs land here with fileId as fallbackName and CloudFileOperationHandler.downloadFromCloudTo re-fetches metadata.
            path.startsWith("cloud://") || path.startsWith("cloud:/") -> fallbackName
            path.startsWith("content:/") -> {
                try {
                    val tail = Uri.decode(path).substringAfterLast("/").substringAfterLast("%2F")
                    // A media URI ends in a row id; the caller's name is then the one that has the extension.
                    if ('.' in tail || '.' !in fallbackName) tail else fallbackName
                } catch (e: Exception) {
                    Timber.w(e, "Failed to decode content URI, using fallback")
                    fallbackName
                }
            }
            path.contains("/") -> path.substringAfterLast("/")
            else -> fallbackName
        }
    }

    protected suspend fun deleteWithSaf(contentUri: String): Boolean {
        return com.sza.fastmediasorter.utils.SafHelper.deleteContentUri(
            context,
            contentUri,
            "BaseFileOperationHandler"
        )
    }

    /** Pre-flight permission check for batch delete BEFORE upload in Move flows. Throws if MediaStore write permission required. */
    @Throws(BatchDeletePermissionRequiredException::class)
    protected suspend fun checkBatchDeletePermissionBeforeMove(sources: List<File>): Unit = withContext(
        Dispatchers.IO
    ) {
        val localPaths = sources.map { getSafePath(it) }.filter { path ->
            !path.startsWith("smb:", ignoreCase = true) && !path.startsWith("sftp:", ignoreCase = true) &&
                !path.startsWith("ftp:", ignoreCase = true) && !path.startsWith("gdrive:", ignoreCase = true) &&
                !path.startsWith("onedrive:", ignoreCase = true) && !path.startsWith("dropbox:", ignoreCase = true) &&
                !path.startsWith("cloud:", ignoreCase = true) && !path.startsWith("content:/")
        }
        if (localPaths.isEmpty()) return@withContext

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val sharedStoragePaths = localPaths.filter { path ->
                path.startsWith("/storage/emulated/0/") &&
                    (
                        path.contains("/Pictures/") || path.contains("/DCIM/") || path.contains("/Movies/") ||
                            path.contains("/Downloads/") || path.contains("/Documents/") || path.contains("/Music/") ||
                            path.contains("/Podcasts/") || path.contains("/Audiobooks/")
                        )
            }
            if (sharedStoragePaths.isEmpty()) return@withContext

            val uris = mutableListOf<Uri>()
            val collections = listOf(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            )

            sharedStoragePaths.forEach { path ->
                if (File(path).exists()) {
                    val selection = "${MediaStore.MediaColumns.DATA} = ?"
                    for (collection in collections) {
                        try {
                            context.contentResolver.query(
                                collection,
                                arrayOf(MediaStore.MediaColumns._ID),
                                selection,
                                arrayOf(path),
                                null
                            )?.use { cursor ->
                                if (cursor.moveToFirst()) {
                                    uris.add(
                                        ContentUris.withAppendedId(
                                            collection,
                                            cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID))
                                        )
                                    )
                                }
                            }
                        } catch (e: Exception) {
                            Timber.w(e, "checkBatchDeletePermission: Failed to query MediaStore for $path")
                        }
                    }
                }
            }

            if (uris.isNotEmpty()) {
                // Use createWriteRequest (NOT createDeleteRequest) to get permission WITHOUT auto-deleting
                try {
                    throw BatchDeletePermissionRequiredException(
                        MediaStore.createWriteRequest(context.contentResolver, uris),
                        uris
                    )
                } catch (e: BatchDeletePermissionRequiredException) {
                    throw e
                } catch (e: Exception) {
                    Timber.e(e, "checkBatchDeletePermission: Error checking permission, proceeding")
                }
            }
        }
    }

    /** Requests batch delete permission AFTER upload. Uses createDeleteRequest (auto-deletes on grant). Always throws. */
    @RequiresApi(Build.VERSION_CODES.R)
    @Throws(BatchDeletePermissionRequiredException::class)
    protected suspend fun requestBatchDeletePermission(filePaths: List<String>, copies: List<String>) {
        val uris = mutableListOf<Uri>()
        filePaths.forEach { path ->
            try {
                val file = File(path)
                val mimeType = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase()) ?: "*/*"
                val collection = when {
                    mimeType.startsWith("image/") -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                    mimeType.startsWith("video/") -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                    mimeType.startsWith("audio/") -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
                    else -> MediaStore.Files.getContentUri("external")
                }
                context.contentResolver.query(
                    collection,
                    arrayOf(MediaStore.MediaColumns._ID),
                    "${MediaStore.MediaColumns.DATA} = ?",
                    arrayOf(path),
                    null
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        uris.add(
                            ContentUris.withAppendedId(
                                collection,
                                cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID))
                            )
                        )
                    }
                }
            } catch (e: Exception) {
                Timber.w(e, "requestBatchDeletePermission: Failed to get URI for $path")
            }
        }
        if (uris.isNotEmpty()) {
            // Use createDeleteRequest - auto-deletes after user grants permission
            throw BatchDeletePermissionRequiredException(
                MediaStore.createDeleteRequest(context.contentResolver, uris),
                uris,
                copies,
            )
        }
    }

    protected fun getSafePath(file: File): String {
        val path = file.path
        if (path.contains("://") || path.startsWith("smb:", ignoreCase = true) ||
            path.startsWith("sftp:", ignoreCase = true) || path.startsWith("ftp:", ignoreCase = true) ||
            path.startsWith("cloud:", ignoreCase = true) || path.startsWith("content:", ignoreCase = true)
        ) {
            return path
        }
        return file.absolutePath
    }

    @Suppress("LongParameterList")
    protected fun buildCopyResult(
        successCount: Int,
        operation: FileOperation.Copy,
        copiedPaths: List<String>,
        errors: List<String>,
        skippedCount: Int = 0,
        skippedPaths: List<String> = emptyList(),
        firstThrowable: Throwable? = null,
        dateNotPreservedReasons: Set<DateNotPreservedReason> = emptySet(),
    ): FileOperationResult = createCopyResult(
        context, successCount, operation, copiedPaths, errors,
        skippedCount, skippedPaths, firstThrowable, dateNotPreservedReasons
    )

    @Suppress("LongParameterList")
    protected fun buildMoveResult(
        successCount: Int,
        operation: FileOperation.Move,
        movedPaths: List<String>,
        errors: List<String>,
        skippedCount: Int = 0,
        skippedPaths: List<String> = emptyList(),
        firstThrowable: Throwable? = null,
        dateNotPreservedReasons: Set<DateNotPreservedReason> = emptySet(),
    ): FileOperationResult = createMoveResult(
        context, successCount, operation, movedPaths, errors,
        skippedCount, skippedPaths, firstThrowable, dateNotPreservedReasons
    )

    protected fun buildDeleteResult(
        successCount: Int,
        operation: FileOperation.Delete,
        deletedPaths: List<String>,
        errors: List<String>,
        softDeleteFallbackPaths: List<String> = emptyList(),
        systemTrashPaths: List<String> = emptyList(),
    ): FileOperationResult = createDeleteResult(
        context,
        successCount,
        operation,
        deletedPaths,
        errors,
        softDeleteFallbackPaths,
        systemTrashPaths,
    )

    open suspend fun listFiles(directoryPath: String): Result<List<String>> = withContext(Dispatchers.IO) {
        val strategy = getStrategyForPath(directoryPath)
            ?: return@withContext Result.failure(IllegalArgumentException("No strategy supports path: $directoryPath"))
        strategy.listFiles(directoryPath)
    }
}

@Suppress("LongParameterList")
private fun createCopyResult(
    context: Context,
    successCount: Int,
    operation: FileOperation.Copy,
    copiedPaths: List<String>,
    errors: List<String>,
    skippedCount: Int,
    skippedPaths: List<String>,
    firstThrowable: Throwable?,
    dateNotPreservedReasons: Set<DateNotPreservedReason>,
): FileOperationResult {
    val totalProcessed = successCount + skippedCount
    return when {
        totalProcessed == operation.sources.size -> FileOperationResult.Success(
            successCount,
            operation,
            copiedPaths,
            skippedCount,
            skippedPaths,
            dateNotPreservedReasons = dateNotPreservedReasons,
        )
        totalProcessed > 0 -> FileOperationResult.PartialSuccess(
            successCount,
            errors.size,
            errors,
            emptyList(),
            skippedCount,
            skippedPaths,
            firstThrowable = firstThrowable,
            dateNotPreservedReasons = dateNotPreservedReasons,
        )
        else -> {
            val errorMessage = errors.joinToString("\n")
            FileOperationResult.Failure(
                error = context.getString(R.string.all_copy_operations_failed, errorMessage),
                errorRes = R.string.all_copy_operations_failed,
                formatArgs = listOf(errorMessage),
                firstThrowable = firstThrowable
            )
        }
    }
}

@Suppress("LongParameterList")
private fun createMoveResult(
    context: Context,
    successCount: Int,
    operation: FileOperation.Move,
    movedPaths: List<String>,
    errors: List<String>,
    skippedCount: Int,
    skippedPaths: List<String>,
    firstThrowable: Throwable?,
    dateNotPreservedReasons: Set<DateNotPreservedReason>,
): FileOperationResult {
    val totalProcessed = successCount + skippedCount
    return when {
        totalProcessed == operation.sources.size -> FileOperationResult.Success(
            successCount,
            operation,
            movedPaths,
            skippedCount,
            skippedPaths,
            dateNotPreservedReasons = dateNotPreservedReasons,
        )
        totalProcessed > 0 -> FileOperationResult.PartialSuccess(
            successCount,
            errors.size,
            errors,
            movedPaths,
            skippedCount,
            skippedPaths,
            firstThrowable = firstThrowable,
            dateNotPreservedReasons = dateNotPreservedReasons,
        )
        else -> {
            val errorMessage = errors.joinToString("\n")
            FileOperationResult.Failure(
                error = context.getString(R.string.all_move_operations_failed, errorMessage),
                errorRes = R.string.all_move_operations_failed,
                formatArgs = listOf(errorMessage),
                firstThrowable = firstThrowable
            )
        }
    }
}

@Suppress("LongParameterList")
private fun createDeleteResult(
    context: Context,
    successCount: Int,
    operation: FileOperation.Delete,
    deletedPaths: List<String>,
    errors: List<String>,
    softDeleteFallbackPaths: List<String>,
    systemTrashPaths: List<String>,
): FileOperationResult = when {
    successCount == operation.files.size -> FileOperationResult.Success(
        successCount,
        operation,
        deletedPaths,
        softDeleteFallbackPaths = softDeleteFallbackPaths,
        systemTrashPaths = systemTrashPaths,
    )
    successCount > 0 -> FileOperationResult.PartialSuccess(
        successCount,
        errors.size,
        errors,
        deletedPaths = deletedPaths,
        softDeleteFallbackPaths = softDeleteFallbackPaths,
        systemTrashPaths = systemTrashPaths,
    )
    else -> FileOperationResult.Failure(
        error = context.getString(R.string.all_delete_operations_failed),
        errorRes = R.string.all_delete_operations_failed,
        formatArgs = emptyList()
    )
}

internal fun isHostUnreachable(throwable: Throwable): Boolean {
    var current: Throwable? = throwable
    var depth = 0
    while (current != null && depth < MAX_UNREACHABLE_CAUSE_DEPTH) {
        if (isUnreachableException(current)) return true
        val next = current.cause
        current = if (next === current) null else next
        depth++
    }
    return false
}

private fun isUnreachableException(throwable: Throwable): Boolean = when (throwable) {
    is SocketTimeoutException,
    is ConnectException,
    is NoRouteToHostException,
    is UnknownHostException,
    is NetworkTimeoutException,
    is NetworkPeerUnreachableException,
    is LocalNetworkPermissionDeniedException -> true
    else -> false
}

/**
 * The `scheme://host[:port]` a remote path addresses. The batch loops read their paths from java.io.File,
 * which folds `sftp://host/..` into `sftp:/host/..` on a device, so the slashes after the scheme are optional;
 * requiring `://` left every device path without a key and the bail-out never fired.
 */
internal fun remoteHostKey(path: String): String? {
    val colon = path.indexOf(':')
    val scheme = if (colon > 0) path.substring(0, colon).lowercase() else null
    val authority = if (scheme != null && scheme in REMOTE_HOST_SCHEMES) {
        path.substring(colon + 1)
            .trimStart('/')
            .substringBefore('/')
            .substringAfterLast('@')
            .lowercase()
            .takeIf { it.isNotEmpty() }
    } else {
        null
    }
    return authority?.let { "$scheme://$it" }
}

internal fun unreachableReasonFor(
    unreachableHosts: Map<String, String>,
    vararg paths: String
): String? = paths.mapNotNull(::remoteHostKey).firstNotNullOfOrNull { unreachableHosts[it] }

internal fun noteIfHostUnreachable(
    unreachableHosts: MutableMap<String, String>,
    error: Throwable,
    vararg paths: String
) {
    if (!isHostUnreachable(error)) return
    val remoteKeys = paths.mapNotNull(::remoteHostKey).distinct()
    if (remoteKeys.size == 1) {
        unreachableHosts.putIfAbsent(remoteKeys.first(), error.message ?: "Host unreachable")
    }
}

private class BatchTransferTracker(
    val unreachableHosts: MutableMap<String, String>,
    val errors: MutableList<String> = mutableListOf(),
    val completedPaths: MutableList<String> = mutableListOf(),
    val skippedPaths: MutableList<String> = mutableListOf(),
    var successCount: Int = 0,
    var skippedCount: Int = 0,
    var firstThrowable: Throwable? = null,
    var stopOnPinRefusal: Boolean = false,
)

private const val MAX_UNREACHABLE_CAUSE_DEPTH = 8
private val REMOTE_HOST_SCHEMES = setOf("sftp", "smb", "ftp")

@Suppress("LongParameterList")
private fun recordTransferFailure(
    context: Context,
    batch: BatchTransferTracker,
    error: Throwable,
    overwrite: Boolean,
    existsRes: Int,
    site: TransferErrorSite,
    fallbackReason: String = error.message ?: "Unknown error",
) {
    if (error is FileExistsException && !overwrite) {
        batch.skippedCount++
        batch.skippedPaths.add(site.destPath)
        return
    }
    val pinRefused = PinRefusedFinder.find(error)
    if (pinRefused != null) {
        batch.firstThrowable = pinRefused
        batch.stopOnPinRefusal = true
    } else {
        batch.firstThrowable = batch.firstThrowable ?: error.takeUnless { it is FileExistsException }
        noteIfHostUnreachable(batch.unreachableHosts, error, site.sourcePath, site.destPath)
    }
    batch.errors.add(transferErrorText(context, error, existsRes, site, fallbackReason))
}

private class TransferErrorSite(val name: String, val sourcePath: String, val destPath: String)

private fun transferErrorText(
    context: Context,
    error: Throwable,
    existsRes: Int,
    site: TransferErrorSite,
    reason: String
): String = if (error is FileExistsException) {
    context.getString(existsRes, error.fileName, error.destinationPath)
} else {
    FileOperationError.formatTransferError(site.name, site.sourcePath, site.destPath, reason)
}
