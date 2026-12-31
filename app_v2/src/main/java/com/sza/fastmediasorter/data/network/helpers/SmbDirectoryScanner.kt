package com.sza.fastmediasorter.data.network.helpers

import com.hierynomus.smbj.share.DiskShare
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.transfer.trash.TrashFolderContract
import com.sza.fastmediasorter.domain.usecase.ScanProgressCallback
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber

/**
 * SMB directory scanning operations with parallel support.
 *
 * Responsibilities:
 * - Recursive directory scanning with parallel execution
 * - File counting and filtering by extensions
 * - Pagination support (offset/limit)
 * - Progress reporting via callbacks
 * - Cancellation support via coroutine context
 *
 * Scanning strategies:
 * - Full recursive scan with parallel subdirectory processing
 * - Limited scan (early exit when maxFiles reached)
 * - Paged scan (skip offset files, collect up to limit)
 * - Non-recursive scan (root folder only)
 * - Count-only scan (no SmbFileInfo creation)
 */
class SmbDirectoryScanner(
    private val smbDispatcher: CoroutineDispatcher
) {

    /**
     * Data class for file information
     */
    data class SmbFileInfo(
        val name: String,
        val path: String,
        val isDirectory: Boolean,
        val size: Long,
        val lastModified: Long,
        val isReadOnly: Boolean = false,
        val isHidden: Boolean = false,
        val isSystem: Boolean = false
    )

    companion object {
        const val FILE_ATTRIBUTE_READONLY = 0x01L
        const val FILE_ATTRIBUTE_HIDDEN = 0x02L
        const val FILE_ATTRIBUTE_SYSTEM = 0x04L
        const val FILE_ATTRIBUTE_DIRECTORY = 0x10L
    }

    /**
     * Parallel recursive directory scanner using coroutines.
     * Launches separate coroutines for each subdirectory to scan them concurrently.
     * Uses dedicated thread pool (smbDispatcher) for blocking SMB I/O operations.
     * Synchronizes access to shared results list and progress callback via Mutex.
     *
     * Performance: 2-3x speedup for deep directory trees (e.g., 72s -> 20-30s for 62k files)
     */
    suspend fun scanDirectoryRecursive(
        share: DiskShare,
        path: String,
        extensions: Set<String>?,
        results: MutableList<SmbFileInfo>,
        progressCallback: ScanProgressCallback? = null,
        lastProgressTime: LongArray = longArrayOf(System.currentTimeMillis()), // Mutable time tracker
        resultsMutex: Mutex = Mutex() // Synchronizes access to results and progress
    ): Unit = coroutineScope {
        try {
            val dirPath = path.trim('/', '\\')

            // Check stop flag BEFORE SMB call
            if (progressCallback?.shouldStop() == true) {
                Timber.d("Stop requested, returning partial results (${results.size} files collected)")
                return@coroutineScope
            }

            // Check cancellation BEFORE SMB call
            if (!isActive) {
                Timber.d("Scan cancelled by user before scanning $dirPath")
                return@coroutineScope
            }

            // Execute blocking SMB list() in dedicated thread pool
            val items = kotlinx.coroutines.withContext(smbDispatcher) {
                share.list(dirPath).toList() // toList() ensures we fetch all data immediately
            }

            for (fileInfo in items) {
                // Check stop flag and cancellation every 100 files (performance optimization);
                // the size read goes under the same mutex the sibling coroutines add under (S3766)
                if (resultsMutex.withLock { results.size } % 100 == 0) {
                    if (progressCallback?.shouldStop() == true) {
                        Timber.d("Stop requested during scan, returning ${results.size} files")
                        return@coroutineScope
                    }
                    if (!isActive) return@coroutineScope
                }

                if (fileInfo.fileName == "." || fileInfo.fileName == "..") continue

                val fullPath = if (dirPath.isEmpty()) {
                    fileInfo.fileName
                } else {
                    "$dirPath/${fileInfo.fileName}"
                }

                val isDirectory = fileInfo.fileAttributes and FILE_ATTRIBUTE_DIRECTORY != 0L

                if (isDirectory) {
                    if (TrashFolderContract.matchesTrashSegment(fileInfo.fileName)) continue

                    // Recursively scan subdirectory in parallel (launched in coroutineScope)
                    this.launch(smbDispatcher) {
                        scanDirectoryRecursive(
                            share,
                            fullPath,
                            extensions,
                            results,
                            progressCallback,
                            lastProgressTime,
                            resultsMutex
                        )
                    }
                } else {
                    // Filter by extension
                    val extension = fileInfo.fileName.substringAfterLast('.', "").lowercase()
                    if (extensions == null || extension in extensions) {
                        val fileSize = fileInfo.endOfFile
                        val lastModified = fileInfo.lastWriteTime.toEpochMillis()

                        val smbFile = SmbFileInfo(
                            name = fileInfo.fileName,
                            path = fullPath,
                            isDirectory = false,
                            size = fileSize,
                            lastModified = lastModified,
                            isReadOnly = fileInfo.fileAttributes and FILE_ATTRIBUTE_READONLY != 0L,
                            isHidden = fileInfo.fileAttributes and FILE_ATTRIBUTE_HIDDEN != 0L,
                            isSystem = fileInfo.fileAttributes and FILE_ATTRIBUTE_SYSTEM != 0L
                        )

                        // Thread-safe add to results
                        resultsMutex.withLock {
                            results.add(smbFile)

                            // Report progress every 10 files or every 500ms
                            val now = System.currentTimeMillis()
                            if (results.size % 10 == 0 || now - lastProgressTime[0] > 500) {
                                progressCallback?.onProgress(results.size)
                                lastProgressTime[0] = now
                            }
                        }
                    }
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            Timber.d("Scan cancelled: ${e.message}")
            throw e // Re-throw to propagate cancellation
        } catch (e: Exception) {
            Timber.w(e, "Failed to scan directory: $path")
            throw e // Re-throw to propagate error to SmbClient
        }
    }

    /**
     * Scan directory recursively with file limit (for lazy loading)
     * Returns true if limit reached
     */
    suspend fun scanDirectoryRecursiveWithLimit(
        share: DiskShare,
        path: String,
        extensions: Set<String>?,
        results: MutableList<SmbFileInfo>,
        maxFiles: Int
    ): Boolean { // Returns true if limit reached
        try {
            if (results.size >= maxFiles) return true

            currentCoroutineContext().ensureActive()

            val dirPath = path.trim('/', '\\')
            val items = share.list(dirPath)

            // First pass: process files (faster, no recursion)
            for (fileInfo in items) {
                if (results.size >= maxFiles) return true

                if (results.size % 50 == 0) currentCoroutineContext().ensureActive()

                if (fileInfo.fileName == "." || fileInfo.fileName == "..") continue

                val isDirectory = fileInfo.fileAttributes and 0x10 != 0L
                if (isDirectory) continue // Skip directories in first pass

                val fullPath = if (dirPath.isEmpty()) {
                    fileInfo.fileName
                } else {
                    "$dirPath/${fileInfo.fileName}"
                }

                val extension = fileInfo.fileName.substringAfterLast('.', "").lowercase()
                if (extensions == null || extension in extensions) {
                    val fileSize = fileInfo.endOfFile
                    val lastModified = fileInfo.lastWriteTime.toEpochMillis()

                    results.add(
                        SmbFileInfo(
                            name = fileInfo.fileName,
                            path = fullPath,
                            isDirectory = false,
                            size = fileSize,
                            lastModified = lastModified,
                            isReadOnly = fileInfo.fileAttributes and FILE_ATTRIBUTE_READONLY != 0L,
                            isHidden = fileInfo.fileAttributes and FILE_ATTRIBUTE_HIDDEN != 0L,
                            isSystem = fileInfo.fileAttributes and FILE_ATTRIBUTE_SYSTEM != 0L
                        )
                    )
                }
            }

            // Second pass: recurse into directories
            for (fileInfo in items) {
                if (results.size >= maxFiles) return true

                currentCoroutineContext().ensureActive()

                if (fileInfo.fileName == "." || fileInfo.fileName == "..") continue

                val isDirectory = fileInfo.fileAttributes and FILE_ATTRIBUTE_DIRECTORY != 0L
                if (!isDirectory) continue // Skip files in second pass

                if (TrashFolderContract.matchesTrashSegment(fileInfo.fileName)) continue

                val fullPath = if (dirPath.isEmpty()) {
                    fileInfo.fileName
                } else {
                    "$dirPath/${fileInfo.fileName}"
                }

                val limitReached = scanDirectoryRecursiveWithLimit(share, fullPath, extensions, results, maxFiles)
                if (limitReached) return true
            }
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.w(e, "Failed to scan directory: $path")
            throw e
        }
        return results.size >= maxFiles
    }

    /**
     * Scan directory non-recursively (root folder only)
     * Used when scanSubdirectories=false
     */
    suspend fun scanDirectoryNonRecursive(
        share: DiskShare,
        path: String,
        extensions: Set<String>?,
        results: MutableList<SmbFileInfo>,
        maxFiles: Int,
        progressCallback: ScanProgressCallback? = null,
        includeDirectories: Boolean = false
    ) {
        try {
            if (results.size >= maxFiles) return

            currentCoroutineContext().ensureActive()

            val dirPath = path.trim('/', '\\')

            Timber.d("SmbDirectoryScanner.scanNonRecursive: dirPath='$dirPath' (root only)")

            val items = share.list(dirPath)

            // Process only files in root folder, skip subdirectories
            for (fileInfo in items) {
                if (results.size >= maxFiles) return

                if (results.size % 50 == 0) currentCoroutineContext().ensureActive()

                if (fileInfo.fileName == "." || fileInfo.fileName == "..") continue

                val isDirectory = fileInfo.fileAttributes and FILE_ATTRIBUTE_DIRECTORY != 0L
                val isReadOnly = fileInfo.fileAttributes and FILE_ATTRIBUTE_READONLY != 0L
                val isHidden = fileInfo.fileAttributes and FILE_ATTRIBUTE_HIDDEN != 0L
                val isSystem = fileInfo.fileAttributes and FILE_ATTRIBUTE_SYSTEM != 0L
                val fullPath = if (dirPath.isEmpty()) {
                    fileInfo.fileName
                } else {
                    "$dirPath/${fileInfo.fileName}"
                }

                if (isDirectory) {
                    if (includeDirectories) {
                        // Add subdirectory to results
                        val lastModified = fileInfo.lastWriteTime.toEpochMillis()
                        results.add(
                            SmbFileInfo(
                                name = fileInfo.fileName,
                                path = fullPath,
                                isDirectory = true,
                                size = 0L, // Directories don't have size
                                lastModified = lastModified,
                                isReadOnly = isReadOnly,
                                isHidden = isHidden,
                                isSystem = isSystem
                            )
                        )
                    }
                    continue // access next item
                }

                val extension = fileInfo.fileName.substringAfterLast('.', "").lowercase()
                if (extensions == null || extension in extensions) {
                    val fileSize = fileInfo.endOfFile
                    val lastModified = fileInfo.lastWriteTime.toEpochMillis()

                    results.add(
                        SmbFileInfo(
                            name = fileInfo.fileName,
                            path = fullPath,
                            isDirectory = false,
                            size = fileSize,
                            lastModified = lastModified,
                            isReadOnly = isReadOnly,
                            isHidden = isHidden,
                            isSystem = isSystem
                        )
                    )

                    // Report progress
                    if (results.size % 10 == 0) {
                        progressCallback?.onProgress(results.size)
                    }
                }
            }

            Timber.d("SmbDirectoryScanner.scanNonRecursive: Found ${results.size} files in root")
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.w(e, "Error scanning directory non-recursively: $path")
            throw e
        }
    }

    /**
     * Scan directory non-recursively with offset/limit support (for pagination)
     */
    suspend fun scanDirectoryNonRecursiveWithOffset(
        share: DiskShare,
        path: String,
        extensions: Set<String>?,
        results: MutableList<SmbFileInfo>,
        offset: Int,
        limit: Int
    ) {
        try {
            currentCoroutineContext().ensureActive()

            val dirPath = path.trim('/', '\\')
            Timber.d("SmbDirectoryScanner.scanNonRecursiveWithOffset: dirPath='$dirPath', offset=$offset, limit=$limit")

            val items = share.list(dirPath)
            var skipped = 0

            for (fileInfo in items) {
                if (results.size >= limit) break

                if (results.size % 50 == 0) currentCoroutineContext().ensureActive()

                if (fileInfo.fileName == "." || fileInfo.fileName == "..") continue

                val isDirectory = fileInfo.fileAttributes and 0x10 != 0L
                if (isDirectory) continue

                val fullPath = if (dirPath.isEmpty()) fileInfo.fileName else "$dirPath/${fileInfo.fileName}"

                val extension = fileInfo.fileName.substringAfterLast('.', "").lowercase()
                if (extensions == null || extension in extensions) {
                    // Skip first 'offset' files
                    if (skipped < offset) {
                        skipped++
                        continue
                    }

                    val fileSize = fileInfo.endOfFile
                    val lastModified = fileInfo.lastWriteTime.toEpochMillis()

                    results.add(
                        SmbFileInfo(
                            name = fileInfo.fileName,
                            path = fullPath,
                            isDirectory = false,
                            size = fileSize,
                            lastModified = lastModified,
                            isReadOnly = fileInfo.fileAttributes and FILE_ATTRIBUTE_READONLY != 0L,
                            isHidden = fileInfo.fileAttributes and FILE_ATTRIBUTE_HIDDEN != 0L,
                            isSystem = fileInfo.fileAttributes and FILE_ATTRIBUTE_SYSTEM != 0L
                        )
                    )
                }
            }

            Timber.d("SmbDirectoryScanner.scanNonRecursiveWithOffset: Returned ${results.size} files")
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.w(e, "Error scanning directory non-recursively with offset: $path")
            throw e
        }
    }

    /**
     * Scan directory with offset/limit support (optimized for pagination)
     * Skips first 'offset' files, collects up to 'limit' files
     */
    suspend fun scanDirectoryWithOffsetLimit(
        share: DiskShare,
        path: String,
        extensions: Set<String>?,
        results: MutableList<SmbFileInfo>,
        offset: Int,
        limit: Int,
        skippedSoFar: Int
    ): Int { // Returns total skipped count
        currentCoroutineContext().ensureActive()
        // Early exit if we collected enough files
        if (results.size >= limit) return skippedSoFar

        var skipped = skippedSoFar
        try {
            val dirPath = path.trim('/', '\\')
            val allItems = share.list(dirPath).toList()

            // Separate files and directories, filter out "." and ".."
            val files = allItems.filter {
                it.fileName != "." && it.fileName != ".." && (it.fileAttributes and 0x10 == 0L)
            }.sortedBy { it.fileName.lowercase() }

            val directories = allItems.filter {
                it.fileName != "." && it.fileName != ".." && (it.fileAttributes and 0x10 != 0L) &&
                    !TrashFolderContract.matchesTrashSegment(it.fileName)
            }.sortedBy { it.fileName.lowercase() }

            // Process files first
            for (fileInfo in files) {
                if (results.size >= limit) break
                currentCoroutineContext().ensureActive()
                skipped = appendPagedFileOrSkip(
                    if (dirPath.isEmpty()) fileInfo.fileName else "$dirPath/${fileInfo.fileName}",
                    fileInfo.endOfFile,
                    fileInfo.lastWriteTime.toEpochMillis(),
                    extensions,
                    results,
                    offset,
                    skipped
                )
            }

            // Then recurse into subdirectories (already sorted)
            for (fileInfo in directories) {
                if (results.size >= limit) break
                currentCoroutineContext().ensureActive()
                val fullPath = if (dirPath.isEmpty()) fileInfo.fileName else "$dirPath/${fileInfo.fileName}"
                skipped = scanDirectoryWithOffsetLimit(share, fullPath, extensions, results, offset, limit, skipped)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "Failed to scan directory with offset/limit: $path")
            throw e
        }
        return skipped
    }

    /**
     * Appends one paged file entry past [offset] to [results], or advances the skip count.
     * Returns the updated skip count. Extracted to keep the paging scan's complexity down.
     */
    private fun appendPagedFileOrSkip(
        fullPath: String,
        endOfFile: Long,
        lastModified: Long,
        extensions: Set<String>?,
        results: MutableList<SmbFileInfo>,
        offset: Int,
        skipped: Int
    ): Int {
        val fileName = fullPath.substringAfterLast('/')
        val matchesExtension = extensions == null ||
            fileName.substringAfterLast('.', "").lowercase() in extensions
        return when {
            !matchesExtension -> skipped
            skipped < offset -> skipped + 1
            else -> {
                results.add(
                    SmbFileInfo(
                        name = fileName,
                        path = fullPath,
                        isDirectory = false,
                        size = endOfFile,
                        lastModified = lastModified
                    )
                )
                skipped
            }
        }
    }

    /**
     * Count media files recursively (optimized, no object creation)
     */
    suspend fun countDirectoryRecursive(
        share: DiskShare,
        path: String,
        extensions: Set<String>?,
        maxCount: Int = 1000,
        currentCount: Int = 0
    ): Int {
        var count = currentCount
        var visited = 0
        try {
            val dirPath = path.trim('/', '\\')

            // Skip the listing entirely once the limit is reached; the loop check would only
            // discard it (S3766)
            for (fileInfo in if (count < maxCount) share.list(dirPath) else emptyList()) {
                if (count >= maxCount) break
                // Cancellation point every ~50 entries, matching the suspend siblings (S3766)
                if (++visited % 50 == 0) currentCoroutineContext().ensureActive()

                if (fileInfo.fileName == "." || fileInfo.fileName == "..") continue

                val isDirectory = fileInfo.fileAttributes and 0x10 != 0L
                if (isDirectory && TrashFolderContract.matchesTrashSegment(fileInfo.fileName)) continue

                val matchesExtension = extensions == null ||
                    fileInfo.fileName.substringAfterLast('.', "").lowercase() in extensions
                count = when {
                    isDirectory -> {
                        val fullPath = if (dirPath.isEmpty()) fileInfo.fileName else "$dirPath/${fileInfo.fileName}"
                        countDirectoryRecursive(share, fullPath, extensions, maxCount, count)
                    }
                    matchesExtension -> count + 1
                    else -> count
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "Failed to count in directory: $path")
        }
        return count
    }

    /**
     * Count media files non-recursively (root folder only)
     */
    suspend fun countDirectoryNonRecursive(
        share: DiskShare,
        path: String,
        extensions: Set<String>?,
        maxCount: Int
    ): Int {
        currentCoroutineContext().ensureActive()
        try {
            val dirPath = path.trim('/', '\\')
            val items = share.list(dirPath)
            var count = 0
            var visited = 0

            for (fileInfo in items) {
                if (count >= maxCount) break
                // Cancellation point every ~50 entries, matching the suspend siblings (S3766)
                if (++visited % 50 == 0) currentCoroutineContext().ensureActive()

                if (fileInfo.fileName == "." || fileInfo.fileName == "..") continue

                val isDirectory = fileInfo.fileAttributes and 0x10 != 0L
                if (isDirectory) continue // Skip subdirectories

                val extension = fileInfo.fileName.substringAfterLast('.', "").lowercase()
                if (extensions == null || extension in extensions) count++
            }

            return count
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "Error counting directory non-recursively: $path")
            return 0
        }
    }
}
