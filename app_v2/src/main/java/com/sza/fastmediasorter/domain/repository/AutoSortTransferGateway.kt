package com.sza.fastmediasorter.domain.repository

import com.sza.fastmediasorter.domain.model.MediaResource

/**
 * Protocol-agnostic file transfer and validation seam for auto-sorting rules,
 * keeping `domain/usecase/autosort` isolated from `data/transfer`.
 */
interface AutoSortTransferGateway {
    suspend fun isResourceReachable(resource: MediaResource): Boolean
    suspend fun isResourceWritable(resource: MediaResource): Boolean
    suspend fun listExistingNames(directoryPath: String): Result<Set<String>>
    suspend fun ensureDirectoryChain(basePath: String, relativeSubfolders: List<String>): Result<String>
    suspend fun findFreeName(directoryPath: String, desiredFileName: String): Result<String>
    suspend fun copyFileToPath(sourcePath: String, destPath: String): Result<String>
    suspend fun moveFileToPath(sourcePath: String, destPath: String): Result<String>
    suspend fun deleteFile(path: String): Result<Unit>
}
