package com.sza.fastmediasorter.domain.usecase

import android.content.Context
import android.net.Uri
import android.os.Build
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.util.InputStreamExt.copyToWithProgress
import com.sza.fastmediasorter.core.util.recoverableSecurityActionIntent
import com.sza.fastmediasorter.domain.transfer.FileOperationError
import com.sza.fastmediasorter.utils.SafHelper
import kotlinx.coroutines.CancellationException
import timber.log.Timber
import java.io.File
import java.io.IOException

internal class LocalMoveFileOperation(
    private val context: Context,
    private val scanNewFile: (String) -> Unit,
    private val deleteViaMediaStore: suspend (String) -> Boolean,
    private val isSharedStorage: (String) -> Boolean
) {

    suspend fun execute(
        operation: FileOperation.Move,
        progressCallback: ByteProgressCallback? = null
    ): FileOperationResult {
        Timber.d("executeMove: Starting local move of ${operation.sources.size} files to ${operation.destination.absolutePath}")

        val errors = mutableListOf<String>()
        val movedPaths = mutableListOf<String>()
        var successCount = 0
        var skippedCount = 0
        val skippedPaths = mutableListOf<String>()
        val total = operation.sources.size
        val destinationPath = operation.destination.path
        val isDestinationTreeUri = destinationPath.startsWith("content:/")
        val awaitingConsent = mutableListOf<FileOperationUseCase.BatchDeletePermissionRequiredException>()

        // The copy stands by the time the source goes, so a source Android must be asked about is collected
        // and one question names all of them; stopping at the first would leave the rest unmoved.
        suspend fun deleteSource(path: String, copy: String): Boolean = try {
            deleteViaMediaStore(path)
        } catch (e: FileOperationUseCase.BatchDeletePermissionRequiredException) {
            awaitingConsent.add(
                FileOperationUseCase.BatchDeletePermissionRequiredException(e.pendingIntent, e.uris, listOf(copy)),
            )
        } catch (e: Exception) {
            // Android 10 grants one file per question; the rerun after a yes copies again and would skip
            // a copy left behind.
            if (e.recoverableSecurityActionIntent() != null && !File(copy).delete()) {
                Timber.w("executeMove: copy stays behind while the source awaits consent: %s", copy)
            }
            throw e
        }

        operation.sources.forEachIndexed { index, source ->
            Timber.d("executeMove: [${index + 1}/$total] Processing ${source.name}")
            progressCallback?.onFileStarted(index + 1, source.name, total)

            val sourcePath = source.path
            val isContentUri = sourcePath.startsWith("content:/")

            try {
                val fileName = if (isContentUri) context.contentSourceName(sourcePath) else source.name

                if (isDestinationTreeUri) {
                    val normalizedTreeUri = SafHelper.normalizeContentUri(destinationPath)
                    val existing = SafHelper.findChildInTree(context, normalizedTreeUri, fileName)
                    if (existing != null && !operation.overwrite) {
                        Timber.i("executeMove: SKIPPED SAF destination - $fileName already exists")
                        skippedCount++
                        skippedPaths.add(existing.uri.toString())
                        return@forEachIndexed
                    }

                    val sourceInput = if (isContentUri) {
                        val normalizedUri = if (sourcePath.startsWith("content://")) sourcePath
                        else sourcePath.replaceFirst("content:/", "content://")
                        context.contentResolver.openInputStream(Uri.parse(normalizedUri))
                    } else {
                        if (!source.exists()) {
                            throw IOException("Source file not found: ${source.absolutePath}")
                        }
                        source.inputStream()
                    } ?: throw IOException("Failed to open source stream")

                    val startTime = System.currentTimeMillis()
                    // The source is deleted only after the copy is committed under its real name.
                    val destDoc = copyIntoSafTree(
                        context = context,
                        input = sourceInput,
                        treeUri = normalizedTreeUri,
                        fileName = fileName,
                        overwrite = operation.overwrite,
                        progressCallback = progressCallback
                    )

                    val deleted = if (isContentUri) {
                        val normalizedUri = if (sourcePath.startsWith("content://")) sourcePath
                        else sourcePath.replaceFirst("content:/", "content://")
                        SafHelper.deleteContentUri(context, normalizedUri, "FileOperationUseCase.executeMove")
                    } else if (isSharedStorage(source.absolutePath) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        deleteSource(source.absolutePath, destDoc.uri.toString())
                    } else {
                        source.delete()
                    }

                    if (!deleted) {
                        throw IOException("Failed to delete source after copy")
                    }

                    val totalDuration = System.currentTimeMillis() - startTime
                    movedPaths.add(destDoc.uri.toString())
                    successCount++
                    Timber.i("executeMove: SUCCESS - $fileName moved to SAF tree in ${totalDuration}ms")
                    scanNewFile(destDoc.uri.toString())
                    return@forEachIndexed
                }

                if (isContentUri) {
                    val normalizedUri = if (sourcePath.startsWith("content://")) sourcePath
                                       else sourcePath.replaceFirst("content:/", "content://")
                    val uri = Uri.parse(normalizedUri)

                    val destFile = File(operation.destination, fileName)

                    if (destFile.exists() && !operation.overwrite) {
                        val destinationName = destFile.parentFile?.name ?: operation.destination.name
                        Timber.i("executeMove: SKIPPED SAF - $fileName (already exists in $destinationName)")
                        skippedCount++
                        skippedPaths.add(destFile.absolutePath)
                        return@forEachIndexed
                    }

                    val startTime = System.currentTimeMillis()

                    writeFileAtomically(destFile) { output ->
                        context.contentResolver.openInputStream(uri)?.use { input ->
                            input.copyToWithProgress(output, progressCallback = progressCallback)
                        } ?: throw IOException("Failed to open SAF URI")
                    }

                    val copyDuration = System.currentTimeMillis() - startTime
                    Timber.d("executeMove: SAF copy completed in ${copyDuration}ms, attempting delete")

                    val deleted = try {
                        com.sza.fastmediasorter.utils.SafHelper.deleteContentUri(
                            context, normalizedUri, "FileOperationUseCase.executeMove"
                        )
                    } catch (e: Exception) {
                        Timber.w(e, "executeMove: Failed to delete SAF source")
                        false
                    }

                    val totalDuration = System.currentTimeMillis() - startTime
                    if (deleted) {
                        movedPaths.add(destFile.absolutePath)
                        successCount++
                        Timber.i("executeMove: SUCCESS - SAF $fileName moved in ${totalDuration}ms")
                    } else {
                        val error = FileOperationError.formatTransferError(
                            fileName,
                            sourcePath,
                            destFile.absolutePath,
                            "Failed to delete source after copy"
                        )
                        Timber.e("executeMove: $error - copied file remains at ${destFile.absolutePath}")
                        errors.add(error)
                    }
                    scanNewFile(destFile.absolutePath)
                    return@forEachIndexed
                }

                val destFile = File(operation.destination, fileName)

                if (source.absolutePath == destFile.absolutePath) {
                    Timber.w("executeMove: Source and destination are the same file - skipping ${source.name}")
                    successCount++
                    movedPaths.add(destFile.absolutePath)
                    return@forEachIndexed
                }

                if (!source.exists()) {
                    val error = "${source.name}\n  Source: ${source.absolutePath}\n  Error: File not found"
                    Timber.e("executeMove: $error")
                    errors.add(error)
                    return@forEachIndexed
                }

                Timber.d("executeMove: Moving ${source.absolutePath} to ${destFile.absolutePath}")

                if (destFile.exists() && !operation.overwrite) {
                    val destinationName = destFile.parentFile?.name ?: operation.destination.name
                    Timber.i("executeMove: SKIPPED - ${source.name} (already exists in $destinationName)")
                    skippedCount++
                    skippedPaths.add(destFile.absolutePath)
                    return@forEachIndexed
                }

                val startTime = System.currentTimeMillis()

                if (!destFile.exists() && source.renameTo(destFile)) {
                    val duration = System.currentTimeMillis() - startTime
                    movedPaths.add(destFile.absolutePath)
                    successCount++
                    Timber.i("executeMove: SUCCESS via rename - ${source.name} moved in ${duration}ms")
                    scanNewFile(destFile.absolutePath)
                } else {
                    Timber.d("executeMove: Rename failed, trying copy+delete for ${source.name}")

                    // The source is deleted only after this returns, so a cancel here keeps it intact.
                    copyFileCancellable(source, destFile, progressCallback)
                    val copyDuration = System.currentTimeMillis() - startTime
                    Timber.d("executeMove: Copy completed in ${copyDuration}ms, attempting delete")

                    val deleted = if (isSharedStorage(source.absolutePath) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        deleteSource(source.absolutePath, destFile.absolutePath)
                    } else {
                        source.delete()
                    }

                    if (deleted) {
                        val totalDuration = System.currentTimeMillis() - startTime
                        movedPaths.add(destFile.absolutePath)
                        successCount++
                        Timber.i("executeMove: SUCCESS via copy+delete - ${source.name} moved in ${totalDuration}ms")
                        scanNewFile(destFile.absolutePath)
                    } else {
                        val error = FileOperationError.formatTransferError(
                            source.name,
                            source.absolutePath,
                            destFile.absolutePath,
                            "Failed to delete source after copy"
                        )
                        Timber.e("executeMove: $error - copied file remains at ${destFile.absolutePath}")
                        errors.add(error)
                    }
                }

            } catch (e: FileOperationUseCase.BatchDeletePermissionRequiredException) {
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e.recoverableSecurityActionIntent() != null) throw e
                val error = FileOperationError.formatTransferError(
                    source.name,
                    source.absolutePath,
                    File(operation.destination, source.name).absolutePath,
                    FileOperationError.extractErrorMessage(e)
                )
                Timber.e(e, "executeMove: ERROR - $error")
                errors.add(error)
            }
        }

        if (awaitingConsent.isNotEmpty()) throw awaitingConsent.combined(context)

        val totalProcessed = successCount + skippedCount
        return when {
            totalProcessed == operation.sources.size -> {
                Timber.i("executeMove: All ${operation.sources.size} files processed (moved: $successCount, skipped: $skippedCount)")
                FileOperationResult.Success(successCount, operation, movedPaths, skippedCount, skippedPaths)
            }
            totalProcessed > 0 -> {
                Timber.w("executeMove: Partial success - $totalProcessed/${operation.sources.size} processed. Errors: $errors")
                FileOperationResult.PartialSuccess(successCount, errors.size, errors, movedPaths, skippedCount, skippedPaths)
            }
            else -> {
                Timber.e("executeMove: All move operations failed. Errors: $errors")
                val errorMessage = errors.joinToString("\n")
                FileOperationResult.Failure(
                    error = context.getString(R.string.all_move_operations_failed, errorMessage),
                    errorRes = R.string.all_move_operations_failed,
                    formatArgs = listOf(errorMessage)
                )
            }
        }
    }
}
