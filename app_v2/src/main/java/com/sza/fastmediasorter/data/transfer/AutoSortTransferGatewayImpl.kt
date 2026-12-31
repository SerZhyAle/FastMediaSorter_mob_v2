package com.sza.fastmediasorter.data.transfer

import com.sza.fastmediasorter.core.util.PathUtils
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.transfer.strategy.LocalOperationStrategy
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.model.allowsWriteOperations
import com.sza.fastmediasorter.domain.repository.AutoSortTransferGateway
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import com.sza.fastmediasorter.domain.repository.SourceDeleteNeedsConsent
import com.sza.fastmediasorter.domain.usecase.CheckLocalFolderWritableUseCase
import com.sza.fastmediasorter.domain.usecase.FileOperationUseCase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Data-layer implementation of [AutoSortTransferGateway] wrapping protocol strategies,
 * tree transfer, reachability checks, and writability checks. This adapter addresses paths
 * without resource IDs; callers owning the resource (`ExecuteAutoSortRulesUseCase` and
 * `UndoAutoSortBatchUseCase`) record `Mutation.Move` and `Mutation.Delete` into
 * `MutationJournal` via `MutationRecorder` (S3376 ADR-1).
 */
@Singleton
class AutoSortTransferGatewayImpl @Inject constructor(
    private val unifiedFileOperationHandler: UnifiedFileOperationHandler,
    private val directoryTreeTransferManager: DirectoryTreeTransferManager,
    private val operationStrategies: Map<String, @JvmSuppressWildcards FileOperationStrategy>,
    private val resourceRepository: ResourceRepository,
    private val checkLocalFolderWritableUseCase: CheckLocalFolderWritableUseCase,
) : AutoSortTransferGateway {

    override suspend fun isResourceReachable(resource: MediaResource): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            when {
                resource.type.isNetworkResource -> resourceRepository.testConnection(resource).isSuccess
                PathUtils.isContentUri(resource.path) -> checkLocalFolderWritableUseCase(resource.path)
                else -> File(resource.path).let { it.exists() && it.isDirectory }
            }
        }.onFailure { throwable ->
            throwable.rethrowIfCancellation()
            Timber.w(throwable, "AutoSortTransferGateway: reachability probe failed for %s", resource.name)
        }.getOrDefault(false)
    }

    override suspend fun isResourceWritable(resource: MediaResource): Boolean = withContext(Dispatchers.IO) {
        if (!resource.allowsWriteOperations()) return@withContext false
        if (resource.type == ResourceType.LOCAL) {
            return@withContext runCatching {
                checkLocalFolderWritableUseCase(resource.path)
            }.onFailure { throwable ->
                throwable.rethrowIfCancellation()
            }.getOrDefault(false)
        }
        true
    }

    override suspend fun listExistingNames(directoryPath: String): Result<Set<String>> = withContext(Dispatchers.IO) {
        runCatching {
            val strategy = strategyFor(directoryPath)
            val exists = strategy.exists(directoryPath).getOrElse { false }
            if (!exists) {
                emptySet()
            } else {
                strategy.listEntries(directoryPath).getOrThrow().map { it.name }.toSet()
            }
        }.onFailure { throwable ->
            throwable.rethrowIfCancellation()
            Timber.w(throwable, "AutoSortTransferGateway: listExistingNames failed for %s", directoryPath)
        }
    }

    override suspend fun ensureDirectoryChain(
        basePath: String,
        relativeSubfolders: List<String>,
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            var currentPath = basePath.trimEnd('/')
            for (segment in relativeSubfolders) {
                val cleanSegment = segment.trim().trim('/')
                if (cleanSegment.isEmpty()) continue
                currentPath = "$currentPath/$cleanSegment"
                val strategy = strategyFor(currentPath)
                val alreadyExists = strategy.exists(currentPath).getOrElse { false }
                if (!alreadyExists) {
                    unifiedFileOperationHandler.executeCreateDirectory(currentPath).getOrThrow()
                }
            }
            currentPath
        }.onFailure { throwable ->
            throwable.rethrowIfCancellation()
            Timber.w(throwable, "AutoSortTransferGateway: ensureDirectoryChain failed for %s", basePath)
        }
    }

    override suspend fun findFreeName(
        directoryPath: String,
        desiredFileName: String,
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val strategy = strategyFor(directoryPath)
            val dirExists = strategy.exists(directoryPath).getOrElse { false }
            if (!dirExists) {
                desiredFileName
            } else {
                unifiedFileOperationHandler.findFreeName(directoryPath, desiredFileName).getOrThrow()
            }
        }.onFailure { throwable ->
            throwable.rethrowIfCancellation()
            Timber.w(
                throwable,
                "AutoSortTransferGateway: findFreeName failed for %s/%s",
                directoryPath,
                desiredFileName,
            )
        }
    }

    override suspend fun moveNeedsConsent(sourcePath: String): Boolean = withContext(Dispatchers.IO) {
        transferProtocolKeyFor(sourcePath) == "local" &&
            (strategyFor(sourcePath) as? LocalOperationStrategy)?.requiresDeleteConsent(sourcePath) == true
    }

    override suspend fun copyFileToPath(sourcePath: String, destPath: String): Result<String> =
        withContext(Dispatchers.IO) {
            copyReportingPath(sourcePath, destPath)
        }

    override suspend fun moveFileToPath(sourcePath: String, destPath: String): Result<String> =
        withContext(Dispatchers.IO) {
            val sourceKey = transferProtocolKeyFor(sourcePath)
            val destKey = transferProtocolKeyFor(destPath)
            if (sourceKey == "local" && destKey == "local") {
                val srcFile = File(sourcePath)
                val dstFile = File(destPath)
                if (!dstFile.exists()) {
                    dstFile.parentFile?.mkdirs()
                    if (srcFile.renameTo(dstFile)) {
                        return@withContext Result.success(destPath)
                    }
                }
            }
            val copied = copyReportingPath(sourcePath, destPath)
            if (copied.isFailure) {
                return@withContext Result.failure(
                    copied.exceptionOrNull() ?: IOException("Failed to copy $sourcePath to $destPath")
                )
            }
            val deleted = deleteFile(sourcePath)
            if (deleted.isFailure) {
                val cause = deleted.exceptionOrNull()
                if (cause is FileOperationUseCase.BatchDeletePermissionRequiredException) {
                    return@withContext Result.failure(SourceDeleteNeedsConsent(copied.getOrThrow()))
                }
                discardCopyOfKeptSource(sourcePath, copied.getOrThrow())
                return@withContext Result.failure(
                    cause ?: IOException("Copied to $destPath, failed to delete source $sourcePath")
                )
            }
            copied
        }

    /** A repeated sort would add one more suffixed copy on every run, so a move that kept its source keeps no copy. */
    private suspend fun discardCopyOfKeptSource(sourcePath: String, copyPath: String) {
        if (!strategyFor(sourcePath).exists(sourcePath).getOrDefault(false)) return
        deleteFile(copyPath).onFailure {
            Timber.w(it, "AutoSortTransferGateway: copy stays behind: %s", copyPath)
        }
    }

    /** Only a document tree renames the address on write; other protocols keep the requested path. */
    private suspend fun copyReportingPath(sourcePath: String, destPath: String): Result<String> =
        directoryTreeTransferManager.copyFileReturningPath(sourcePath, destPath, overwrite = false)
            .map { written -> if (PathUtils.isContentUri(destPath)) written else destPath }

    override suspend fun deleteFile(path: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            strategyFor(path).deleteFile(path).getOrThrow()
        }.onFailure { throwable ->
            throwable.rethrowIfCancellation()
        }
    }

    private fun strategyFor(path: String): FileOperationStrategy {
        val key = transferProtocolKeyFor(path)
        return operationStrategies[key]
            ?: error("No FileOperationStrategy registered for protocol: $key")
    }
}
