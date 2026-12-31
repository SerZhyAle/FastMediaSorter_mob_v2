package com.sza.fastmediasorter.data.transfer.strategy

import android.content.Context
import com.sza.fastmediasorter.core.storage.writeSynced
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.transfer.FileExistsException
import com.sza.fastmediasorter.data.transfer.FileOperationStrategy
import com.sza.fastmediasorter.domain.usecase.ByteProgressCallback
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.FileInputStream
import javax.inject.Inject

class TrashRenameUnavailableException(
    val sourcePath: String,
    val reason: String,
) : Exception("Trash rename unavailable for $sourcePath: $reason")

/**
 * Strategy for local file system operations.
 * Handles standard file:// and local path operations.
 */
class LocalOperationStrategy @Inject constructor(
    @ApplicationContext private val context: Context,
    // S0189: registry of deferred new-note intents; LOCAL notes are written on first Save.
    private val stagingRegistry: com.sza.fastmediasorter.data.local.staging.LocalStagingRegistry,
) : FileOperationStrategy {
    
    override suspend fun copyFile(
        source: String,
        destination: String,
        overwrite: Boolean,
        progressCallback: ByteProgressCallback?
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            val sourceFile = File(source)
            val destFile = File(destination)
            
            if (!sourceFile.exists()) {
                return@withContext Result.failure(Exception("Source file does not exist: $source"))
            }
            
            if (destFile.exists() && !overwrite) {
                return@withContext Result.failure(FileExistsException(destFile.name, destination, isMove = false))
            }
            
            // Create parent directories if needed
            destFile.parentFile?.mkdirs()
            
            // The destination is ours (it did not exist, or overwrite was granted): a half-written
            // file left behind would look like a finished copy in the next listing.
            FileInputStream(sourceFile).use { input ->
                destFile.writeSynced { output ->
                    val buffer = ByteArray(8192)
                    var bytesRead: Int
                    var totalBytes = 0L
                    val fileSize = sourceFile.length()

                    while (input.read(buffer).also { bytesRead = it } != -1) {
                        // Without a per-chunk check a cancelled multi-GB copy runs to the end.
                        ensureActive()
                        output.write(buffer, 0, bytesRead)
                        totalBytes += bytesRead
                        progressCallback?.onProgress(totalBytes, fileSize, 0L)
                    }
                }
            }

            Timber.d("LocalOperationStrategy: Copied ${sourceFile.name} (${destFile.length()} bytes)")
            Result.success(destination)
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "LocalOperationStrategy: Copy failed - $source -> $destination")
            Result.failure(e)
        }
    }
    
    override suspend fun moveFile(source: String, destination: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val sourceFile = File(source)
            val destFile = File(destination)
            
            if (!sourceFile.exists()) {
                return@withContext Result.failure(Exception("Source file does not exist: $source"))
            }
            
            // Try atomic rename first (same filesystem)
            if (sourceFile.renameTo(destFile)) {
                Timber.d("LocalOperationStrategy: Moved ${sourceFile.name} via rename")
                return@withContext Result.success(Unit)
            }

            if (isSharedStoragePath(source) &&
                android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R &&
                !hasManageMediaPermission() &&
                !hasAllFilesAccess()
            ) {
                // Copy+delete cannot remove the original here and would leave a phantom duplicate.
                throw TrashRenameUnavailableException(
                    sourcePath = source,
                    reason = "shared storage on API ${android.os.Build.VERSION.SDK_INT} without MANAGE_MEDIA"
                )
            }
            
            // Fallback: copy + delete
            val copyResult = copyFile(source, destination, overwrite = true, progressCallback = null)
            if (copyResult.isFailure) {
                return@withContext Result.failure(copyResult.exceptionOrNull() ?: Exception("Copy failed"))
            }
            
            if (!sourceFile.delete()) {
                // The original stays, so the copy would be a duplicate of a file that was never moved.
                if (sourceFile.exists() && !destFile.delete()) {
                    Timber.w("LocalOperationStrategy: Could not remove the copy left at $destination")
                }
                return@withContext Result.failure(Exception("Copied but failed to delete source"))
            }
            
            Timber.d("LocalOperationStrategy: Moved ${sourceFile.name} via copy+delete")
            Result.success(Unit)
        } catch (e: TrashRenameUnavailableException) {
            throw e
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "LocalOperationStrategy: Move failed - $source -> $destination")
            Result.failure(e)
        }
    }
    
    override suspend fun deleteFile(path: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val file = File(path)
            
            if (!file.exists()) {
                Timber.w("LocalOperationStrategy: File does not exist for deletion: $path")
                return@withContext Result.success(Unit) // Already deleted
            }
            
            // Android 10+ (Scoped Storage): For shared storage, use MediaStore
            // For app-private storage (like cache), use File.delete()
            val isSharedStorage = isSharedStoragePath(path)
            
            if (isSharedStorage && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                // Use MediaStore to delete from shared storage
                Timber.d("LocalOperationStrategy: Using MediaStore for deletion: $path")
                val deleted = deleteViaMediaStore(path)
                if (deleted) {
                    Timber.d("LocalOperationStrategy: Deleted via MediaStore: ${file.name}")
                    Result.success(Unit)
                } else {
                    Result.failure(Exception("Failed to delete via MediaStore: $path"))
                }
            } else {
                // Use File.delete() for app-private storage
                if (file.delete()) {
                    Timber.d("LocalOperationStrategy: Deleted ${file.name}")
                    Result.success(Unit)
                } else {
                    Result.failure(Exception("Failed to delete file: $path"))
                }
            }
        } catch (e: com.sza.fastmediasorter.domain.usecase.FileOperationUseCase.BatchDeletePermissionRequiredException) {
            // Re-throw permission exception - don't wrap in Result
            throw e
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "LocalOperationStrategy: Delete failed - $path")
            Result.failure(e)
        }
    }
    
    internal suspend fun deleteViaMediaStore(filePath: String): Boolean = withContext(Dispatchers.IO) {
        Timber.d("LocalOperationStrategy.deleteViaMediaStore: ENTRY - filePath=$filePath, API=${android.os.Build.VERSION.SDK_INT}")
        
        // Direct deletion is permitted when the app holds MANAGE_MEDIA (API 31+) OR All-Files-Access
        // (MANAGE_EXTERNAL_STORAGE, API 30+). Both bypass the MediaStore consent dialog, which is
        // unreachable from a headless/background worker. Without the All-Files-Access branch a
        // scheduled MOVE with that permission granted loops forever - it re-uploads the originals each
        // run and then fails to delete them via the consent path (S0710).
        if (canDeleteDirectly()) {
            return@withContext directDeleteAndUnindex(filePath)
        }

        // From Android 11 on a plain delete removes the app's own files without a question and refuses
        // everybody else's. Asking for an own file would leave it on disk in a run without a screen.
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R && File(filePath).delete()) {
            Timber.d("LocalOperationStrategy: Deleted own file directly: $filePath")
            return@withContext true
        }
        
        var cursor: android.database.Cursor? = null
        try {
            val file = File(filePath)
            val mimeType = android.webkit.MimeTypeMap.getSingleton()
                .getMimeTypeFromExtension(file.extension.lowercase()) ?: "*/*"
            
            // Determine correct MediaStore collection based on MIME type
            val collection = when {
                mimeType.startsWith("image/") -> android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                mimeType.startsWith("video/") -> android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                mimeType.startsWith("audio/") -> android.provider.MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
                else -> null // Non-media files - use fallback
            }
            
            // If not a media file, skip MediaStore and use direct delete
            if (collection == null) {
                Timber.d("LocalOperationStrategy: Non-media file ($mimeType), skipping MediaStore")
                return@withContext file.delete()
            }
            
            val selection = "${android.provider.MediaStore.MediaColumns.DATA} = ?"
            val selectionArgs = arrayOf(filePath)
            
            // Query for the ID from appropriate media collection
            cursor = context.contentResolver.query(
                collection, 
                arrayOf(android.provider.MediaStore.MediaColumns._ID), 
                selection, 
                selectionArgs, 
                null
            )
            
            val count = cursor?.count ?: 0
            Timber.d("LocalOperationStrategy: MediaStore query for $filePath found $count rows in $collection")
            
            if (cursor != null && cursor.moveToFirst()) {
                val idColumn = cursor.getColumnIndexOrThrow(android.provider.MediaStore.MediaColumns._ID)
                val id = cursor.getLong(idColumn)
                val contentUri = android.content.ContentUris.withAppendedId(collection, id)
                cursor.close() // Close early before delete
                cursor = null
                
                Timber.d("LocalOperationStrategy: Attempting delete with media URI: $contentUri")
                
                // On Android 11+, use createDeleteRequest for batch delete with single user prompt
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                    try {
                        // This method requests permission for batch delete with ONE dialog
                        val pendingIntent = android.provider.MediaStore.createDeleteRequest(
                            context.contentResolver,
                            listOf(contentUri)
                        )
                        
                        // Throw special exception with PendingIntent for UI to handle
                        Timber.i("LocalOperationStrategy: Batch delete permission required, throwing exception")
                        throw com.sza.fastmediasorter.domain.usecase.FileOperationUseCase.BatchDeletePermissionRequiredException(
                            pendingIntent, 
                            listOf(contentUri)
                        )
                    } catch (e: com.sza.fastmediasorter.domain.usecase.FileOperationUseCase.BatchDeletePermissionRequiredException) {
                        // Re-throw our custom exception
                        throw e
                    } catch (e: Exception) {
                        e.rethrowIfCancellation()
                        Timber.w(e, "LocalOperationStrategy: createDeleteRequest failed, falling back to regular delete")
                        // Fall through to try regular delete
                    }
                }
                
                // Android 10 or fallback: try direct delete (may throw RecoverableSecurityException)
                try {
                    val deletedRows = context.contentResolver.delete(contentUri, null, null)
                    Timber.d("LocalOperationStrategy: MediaStore delete result: $deletedRows rows deleted")
                    
                    if (deletedRows > 0) {
                        return@withContext true
                    }
                } catch (securityException: SecurityException) {
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                        // On Android 10+, check if this is a RecoverableSecurityException
                        val recoverableSecurityException = securityException as? android.app.RecoverableSecurityException
                        if (recoverableSecurityException != null) {
                            Timber.w("LocalOperationStrategy: RecoverableSecurityException for $filePath - need user permission")
                            // Re-throw to be handled by UI layer
                            throw recoverableSecurityException
                        }
                    }
                    // Non-recoverable SecurityException - log and fall through to File.delete()
                    Timber.w(securityException, "LocalOperationStrategy: SecurityException (non-recoverable) for $filePath")
                }
            } else {
                Timber.w("LocalOperationStrategy: File not found in MediaStore: $filePath")
            }
            
            // Fallback: If MediaStore delete failed (e.g. file not indexed), try File.delete()
            if (file.exists() && file.delete()) {
                Timber.d("LocalOperationStrategy: Fallback File.delete() succeeded for $filePath")
                return@withContext true
            } else {
                Timber.w("LocalOperationStrategy: Fallback File.delete() failed for $filePath (exists=${file.exists()})")
                return@withContext false
            }
        } catch (e: com.sza.fastmediasorter.domain.usecase.FileOperationUseCase.BatchDeletePermissionRequiredException) {
            // Re-throw our custom exception
            throw e
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            // Re-throw RecoverableSecurityException to be handled by caller/UI
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q &&
                e is android.app.RecoverableSecurityException) {
                Timber.i("LocalOperationStrategy: Propagating RecoverableSecurityException to UI layer")
                throw e
            }
            
            Timber.e(e, "LocalOperationStrategy: MediaStore delete failed for: $filePath")
            
            // One last try with File.delete() for other exceptions
            try {
                val file = File(filePath)
                if (file.exists() && file.delete()) {
                    Timber.d("LocalOperationStrategy: Exception fallback File.delete() succeeded for $filePath")
                    true
                } else {
                    false
                }
            } catch (e2: Exception) {
                false
            }
        } finally {
            cursor?.close()
        }
    }
    
    override suspend fun exists(path: String): Result<Boolean> =
        safeIo("LocalOperationStrategy.exists($path)") { File(path).exists() }
    
    override suspend fun createDirectory(path: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val dir = File(path)
            if (dir.exists() && dir.isDirectory) {
                Result.success(Unit)
            } else if (dir.mkdirs()) {
                Result.success(Unit)
            } else {
                 // Double check in case of race condition
                 if (dir.exists() && dir.isDirectory) Result.success(Unit) 
                 else Result.failure(Exception("Failed to create directory: $path"))
            }
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "LocalOperationStrategy: Create directory failed - $path")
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
            // S0189: defer file creation. Validate parent dir + name conflict, but do NOT touch
            // the filesystem here - the editor decides whether the user actually wants this note.
            // The file is written by SaveTextNoteUseCase on first Save; Cancel leaves nothing.
            val parent = File(parentPath)
            if (!parent.exists() || !parent.isDirectory) {
                return@withContext Result.failure(Exception("Parent path is not a directory: $parentPath"))
            }
            val target = File(parent, fileName)
            if (target.exists()) {
                return@withContext Result.failure(Exception("File already exists: ${target.absolutePath}"))
            }
            stagingRegistry.register(
                file = target,
                targetResourceId = resourceId,
                targetParentPath = parentPath,
                intendedName = fileName,
                kind = com.sza.fastmediasorter.data.local.staging.StagedKind.TEXT_NOTE,
                location = com.sza.fastmediasorter.data.local.staging.LocalStagingRegistry.Location.LOCAL_DEFERRED,
            )
            Result.success(target.absolutePath)
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "LocalOperationStrategy: createTextFile failed - $parentPath/$fileName")
            Result.failure(e)
        }
    }

    override suspend fun writeFile(path: String, content: String): Result<Unit> =
        safeIo("LocalOperationStrategy.writeFile($path)") { File(path).writeText(content) }

    override suspend fun readFile(path: String): Result<String> = withContext(Dispatchers.IO) {
        try {
            val file = File(path)
            if (file.exists()) {
                Result.success(file.readText())
            } else {
                Result.failure(java.io.FileNotFoundException("File not found: $path"))
            }
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "LocalOperationStrategy: readFile failed - $path")
            Result.failure(e)
        }
    }

    override suspend fun listFiles(path: String): Result<List<String>> = withContext(Dispatchers.IO) {
        try {
            val file = File(path)
            if (!file.exists() || !file.isDirectory) {
                return@withContext Result.failure(java.io.FileNotFoundException("Directory not found: $path"))
            }
            // Return list of absolute paths
            val filesElement = file.listFiles()?.map { it.absolutePath } ?: emptyList()
            Result.success(filesElement)
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "LocalOperationStrategy: listFiles failed - $path")
            Result.failure(e)
        }
    }
    
    override fun supportsProtocol(path: String): Boolean {
        // Supports local file paths (no protocol prefix or file:// prefix)
        return !path.startsWith("smb://") &&
               !path.startsWith("sftp://") &&
               !path.startsWith("ftp://") &&
               !path.startsWith("content:/") &&
               !path.contains("://") || path.startsWith("file://")
    }
    
    override fun getProtocolName(): String = "local"
    
    // ==================== Directory Operations ====================
    
    override suspend fun deleteDirectory(
        path: String,
        progressCallback: ((Int, Int, String) -> Unit)?
    ): Result<Int> = withContext(Dispatchers.IO) {
        try {
            val dir = File(path)
            if (!dir.exists()) {
                return@withContext Result.failure(java.io.FileNotFoundException("Directory not found: $path"))
            }
            if (!dir.isDirectory) {
                return@withContext Result.failure(IllegalArgumentException("Path is not a directory: $path"))
            }
            
            // Count total files first for progress
            val allFiles = mutableListOf<File>()
            collectAllFiles(dir, allFiles)
            val totalCount = allFiles.size
            
            var deletedCount = 0
            
            // Delete files first (bottom-up approach)
            for (file in allFiles.sortedByDescending { it.absolutePath.length }) {
                progressCallback?.invoke(deletedCount, totalCount, file.name)
                if (file.delete()) {
                    deletedCount++
                } else {
                    Timber.w("LocalOperationStrategy: Failed to delete: ${file.absolutePath}")
                }
            }
            
            // Delete the directory itself
            if (dir.delete()) {
                deletedCount++
            }
            
            Timber.d("LocalOperationStrategy: Deleted directory $path ($deletedCount items)")
            Result.success(deletedCount)
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "LocalOperationStrategy: Delete directory failed - $path")
            Result.failure(e)
        }
    }
    
    /**
     * S1325: a symlink pointing at an ancestor turns this walk into an endless recursion, so a
     * directory is entered once per canonical path and the descent stops at [MAX_DIRECTORY_DEPTH].
     * Hitting either limit is logged - a silently truncated tree would report a successful copy of
     * a folder that is missing entries.
     */
    private fun collectAllFiles(
        dir: File,
        result: MutableList<File>,
        visited: MutableSet<String> = mutableSetOf(),
        depth: Int = 0,
    ) {
        if (depth > MAX_DIRECTORY_DEPTH) {
            Timber.w("LocalOperationStrategy: depth limit reached at ${dir.absolutePath}")
            return
        }
        val canonicalPath = runCatching { dir.canonicalPath }.getOrDefault(dir.absolutePath)
        if (!visited.add(canonicalPath)) {
            Timber.w("LocalOperationStrategy: cycle skipped at ${dir.absolutePath}")
            return
        }
        dir.listFiles()?.forEach { file ->
            if (file.isDirectory) {
                collectAllFiles(file, result, visited, depth + 1)
            }
            result.add(file)
        }
    }
    
    override suspend fun renameDirectory(
        oldPath: String,
        newPath: String
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            val oldDir = File(oldPath)
            val newDir = File(newPath)
            
            if (!oldDir.exists()) {
                return@withContext Result.failure(java.io.FileNotFoundException("Directory not found: $oldPath"))
            }
            if (!oldDir.isDirectory) {
                return@withContext Result.failure(IllegalArgumentException("Path is not a directory: $oldPath"))
            }
            if (newDir.exists()) {
                return@withContext Result.failure(IllegalStateException("Destination already exists: $newPath"))
            }
            
            if (oldDir.renameTo(newDir)) {
                Timber.d("LocalOperationStrategy: Renamed directory $oldPath -> $newPath")
                Result.success(newPath)
            } else {
                Result.failure(Exception("Failed to rename directory"))
            }
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "LocalOperationStrategy: Rename directory failed - $oldPath -> $newPath")
            Result.failure(e)
        }
    }
    
    override suspend fun copyDirectory(
        source: String,
        destination: String,
        progressCallback: ((Int, Int, String) -> Unit)?
    ): Result<Int> = withContext(Dispatchers.IO) {
        try {
            val sourceDir = File(source)
            val destDir = File(destination)
            
            if (!sourceDir.exists()) {
                return@withContext Result.failure(java.io.FileNotFoundException("Source directory not found: $source"))
            }
            if (!sourceDir.isDirectory) {
                return@withContext Result.failure(IllegalArgumentException("Source is not a directory: $source"))
            }
            
            // Collect all files to copy
            val allFiles = mutableListOf<File>()
            collectAllFiles(sourceDir, allFiles)
            val filesToCopy = allFiles.filter { it.isFile }
            val totalCount = filesToCopy.size
            
            if (!destDir.mkdirs() && !destDir.exists()) {
                return@withContext Result.failure(Exception("Failed to create destination directory: $destination"))
            }
            
            var copiedCount = 0
            
            for (file in filesToCopy) {
                progressCallback?.invoke(copiedCount, totalCount, file.name)
                
                // Calculate relative path and destination
                val relativePath = file.absolutePath.removePrefix(sourceDir.absolutePath)
                val destFile = File(destDir, relativePath)
                
                // Create parent directories if needed
                destFile.parentFile?.mkdirs()
                
                // Copy file
                file.copyTo(destFile, overwrite = true)
                copiedCount++
            }
            
            Timber.d("LocalOperationStrategy: Copied directory $source -> $destination ($copiedCount files)")
            Result.success(copiedCount)
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "LocalOperationStrategy: Copy directory failed - $source -> $destination")
            Result.failure(e)
        }
    }
    
    /** One `File.listFiles()` pass already knows type and size, so the default's per-entry probe is skipped. */
    override suspend fun listEntries(
        path: String
    ): Result<List<com.sza.fastmediasorter.data.transfer.DirectoryEntry>> = withContext(Dispatchers.IO) {
        try {
            val dir = File(path)
            if (!dir.exists() || !dir.isDirectory) {
                return@withContext Result.failure(java.io.FileNotFoundException("Directory not found: $path"))
            }
            val entries = dir.listFiles()?.map { child ->
                com.sza.fastmediasorter.data.transfer.DirectoryEntry(
                    path = child.absolutePath,
                    name = child.name,
                    isDirectory = child.isDirectory,
                    size = if (child.isFile) child.length() else 0L,
                )
            } ?: emptyList()
            Result.success(entries)
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "LocalOperationStrategy: listEntries failed - $path")
            Result.failure(e)
        }
    }

    override suspend fun isDirectory(path: String): Result<Boolean> =
        safeIo("LocalOperationStrategy.isDirectory($path)") { File(path).let { it.exists() && it.isDirectory } }
    
    override suspend fun getDirectoryInfo(path: String): Result<com.sza.fastmediasorter.data.transfer.DirectoryInfo> = withContext(Dispatchers.IO) {
        try {
            val dir = File(path)
            if (!dir.exists() || !dir.isDirectory) {
                return@withContext Result.failure(java.io.FileNotFoundException("Directory not found: $path"))
            }
            
            val allFiles = mutableListOf<File>()
            collectAllFiles(dir, allFiles)
            val totalSize = allFiles.filter { it.isFile }.sumOf { it.length() }
            
            Result.success(
                com.sza.fastmediasorter.data.transfer.DirectoryInfo(
                    path = path,
                    name = dir.name,
                    childCount = dir.listFiles()?.size ?: 0,
                    totalSize = totalSize,
                    lastModified = dir.lastModified()
                )
            )
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "LocalOperationStrategy: getDirectoryInfo failed - $path")
            Result.failure(e)
        }
    }

    internal fun isSharedStoragePath(path: String): Boolean {
        return path.startsWith("/storage/emulated/0/") &&
            !path.contains("/Android/data/") &&
            !path.contains("/Android/obb/")
    }

    private fun hasManageMediaPermission(): Boolean {
        return try {
            context.checkSelfPermission(android.Manifest.permission.MANAGE_MEDIA) == android.content.pm.PackageManager.PERMISSION_GRANTED
        } catch (e: Exception) {
            false
        }
    }

    private fun hasAllFilesAccess(): Boolean {
        return android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R &&
            android.os.Environment.isExternalStorageManager()
    }

    /** True when the app can delete shared-storage files directly, without a MediaStore consent dialog. */
    private fun canDeleteDirectly(): Boolean {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S && hasManageMediaPermission()) return true
        return hasAllFilesAccess()
    }

    /**
     * Whether removing [path] would need the MediaStore consent dialog.
     *
     * S3359: the watch asks this phone to delete an original it has just copied, and that request is
     * served by a listener service with no Activity to show a prompt on. The answer reuses
     * [canDeleteDirectly] rather than restating the permission rule, so whatever counts as a direct
     * delete keeps counting the same for both callers. A caller that gets `true` must leave the file
     * alone: [deleteFile] would reach `createDeleteRequest` and raise
     * [com.sza.fastmediasorter.domain.usecase.FileOperationUseCase.BatchDeletePermissionRequiredException]
     * at a caller with nothing to launch it with.
     */
    internal fun requiresDeleteConsent(path: String): Boolean =
        android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q &&
            isSharedStoragePath(path) &&
            !canDeleteDirectly() &&
            !isOwnMediaRow(path)

    /** Android 11+ deletes a file this app wrote without a question; a reinstall drops the ownership. */
    private fun isOwnMediaRow(path: String): Boolean {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R) return false
        val owner = android.provider.MediaStore.MediaColumns.OWNER_PACKAGE_NAME
        return try {
            context.contentResolver.query(
                android.provider.MediaStore.Files.getContentUri("external"),
                arrayOf(owner),
                "${android.provider.MediaStore.MediaColumns.DATA} = ?",
                arrayOf(path),
                null
            )?.use { it.moveToFirst() && it.getString(0) == context.packageName } == true
        } catch (e: IllegalArgumentException) {
            Timber.w(e, "LocalOperationStrategy: owner of $path is unknown")
            false
        } catch (e: SecurityException) {
            Timber.w(e, "LocalOperationStrategy: owner of $path is not readable")
            false
        }
    }

    companion object {
        /** Deepest directory level the recursive walk descends into before it gives up. */
        private const val MAX_DIRECTORY_DEPTH = 64
    }

    /** Direct File.delete() plus a best-effort MediaStore index cleanup. Caller must hold a direct-delete permission. */
    private fun directDeleteAndUnindex(filePath: String): Boolean {
        val file = File(filePath)
        val deleted = file.delete()
        if (deleted) {
            try {
                context.contentResolver.delete(
                    android.provider.MediaStore.Files.getContentUri("external"),
                    "${android.provider.MediaStore.MediaColumns.DATA} = ?",
                    arrayOf(filePath)
                )
                android.media.MediaScannerConnection.scanFile(context, arrayOf(filePath), null, null)
            } catch (e: Exception) {
                Timber.w(e, "Failed to remove from MediaStore index, but file deleted")
            }
        }
        return deleted
    }
}
