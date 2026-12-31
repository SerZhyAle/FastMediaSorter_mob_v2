package com.sza.fastmediasorter.domain.usecase

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.storage.SyncedFileOutputStream
import com.sza.fastmediasorter.core.storage.openSyncedOutputStream
import com.sza.fastmediasorter.core.util.InputStreamExt.copyToWithProgress
import com.sza.fastmediasorter.data.transfer.FileExistsException
import com.sza.fastmediasorter.data.transfer.TempFileNamingStrategy
import com.sza.fastmediasorter.domain.transfer.FileOperationError
import com.sza.fastmediasorter.domain.transfer.TransferFailureDigest
import com.sza.fastmediasorter.utils.SafHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

// A pending document has a stable name, so writers must not replace another transfer's pending copy.
private val safWriteMutex = Mutex()

internal class LocalCopyFileOperation(
    private val context: Context,
    private val scanNewFile: (String) -> Unit
) {

    suspend fun execute(
        operation: FileOperation.Copy,
        progressCallback: ByteProgressCallback? = null
    ): FileOperationResult {
        Timber.d("executeCopy: Starting local copy of ${operation.sources.size} files to ${operation.destination.absolutePath}")

        val errors = mutableListOf<String>()
        val copiedPaths = mutableListOf<String>()
        var successCount = 0
        var skippedCount = 0
        val skippedPaths = mutableListOf<String>()
        val total = operation.sources.size
        val destinationPath = operation.destination.path
        val isDestinationTreeUri = destinationPath.startsWith("content:/")

        operation.sources.forEachIndexed { index, source ->
            Timber.d("executeCopy: [${index + 1}/$total] Processing ${source.name}")
            progressCallback?.onFileStarted(index + 1, source.name, total)

            val sourcePath = source.path
            val isContentUri = sourcePath.startsWith("content:/")

            try {
                val fileName = if (isContentUri) context.contentSourceName(sourcePath) else source.name

                if (isDestinationTreeUri) {
                    val normalizedTreeUri = SafHelper.normalizeContentUri(destinationPath)
                    val existing = SafHelper.findChildInTree(context, normalizedTreeUri, fileName)
                    if (existing != null && !operation.overwrite) {
                        Timber.i("executeCopy: SKIPPED SAF destination - $fileName already exists")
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
                    val destDoc = copyIntoSafTree(
                        context = context,
                        input = sourceInput,
                        treeUri = normalizedTreeUri,
                        fileName = fileName,
                        overwrite = operation.overwrite,
                        progressCallback = progressCallback
                    )

                    val duration = System.currentTimeMillis() - startTime
                    copiedPaths.add(destDoc.uri.toString())
                    successCount++
                    Timber.i("executeCopy: SUCCESS - $fileName copied to SAF tree in ${duration}ms")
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
                        Timber.i("executeCopy: SKIPPED SAF - $fileName (already exists in $destinationName)")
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

                    val duration = System.currentTimeMillis() - startTime
                    copiedPaths.add(destFile.absolutePath)
                    successCount++
                    Timber.i("executeCopy: SUCCESS - SAF $fileName copied in ${duration}ms")
                    scanNewFile(destFile.absolutePath)
                    return@forEachIndexed
                }

                val destFile = File(operation.destination, fileName)

                if (source.absolutePath == destFile.absolutePath) {
                    Timber.w("executeCopy: Source and destination are the same file - skipping ${source.name}")
                    successCount++
                    copiedPaths.add(destFile.absolutePath)
                    return@forEachIndexed
                }

                if (!source.exists()) {
                    val error = "${source.name}\n  Source: ${source.absolutePath}\n  Error: File not found"
                    Timber.e("executeCopy: $error")
                    errors.add(error)
                    return@forEachIndexed
                }

                Timber.d("executeCopy: Target: ${destFile.absolutePath}, size=${source.length()} bytes")

                if (destFile.exists() && !operation.overwrite) {
                    val destinationName = destFile.parentFile?.name ?: operation.destination.name
                    Timber.i("executeCopy: SKIPPED - ${source.name} (already exists in $destinationName)")
                    skippedCount++
                    skippedPaths.add(destFile.absolutePath)
                    return@forEachIndexed
                }

                val startTime = System.currentTimeMillis()
                copyFileCancellable(source, destFile, progressCallback)
                val duration = System.currentTimeMillis() - startTime

                copiedPaths.add(destFile.absolutePath)
                successCount++
                Timber.i("executeCopy: SUCCESS - ${source.name} copied in ${duration}ms")
                scanNewFile(destFile.absolutePath)

            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val error = FileOperationError.formatTransferError(
                    source.name,
                    source.absolutePath,
                    operation.destination.absolutePath,
                    FileOperationError.extractErrorMessage(e)
                )
                Timber.e(e, "executeCopy: ERROR - $error")
                errors.add(error)
            }
        }

        val totalProcessed = successCount + skippedCount
        return when {
            totalProcessed == operation.sources.size -> {
                Timber.i("executeCopy: All ${operation.sources.size} files processed (copied: $successCount, skipped: $skippedCount)")
                FileOperationResult.Success(successCount, operation, copiedPaths, skippedCount, skippedPaths)
            }
            totalProcessed > 0 -> {
                Timber.w("executeCopy: Partial success - $totalProcessed/${operation.sources.size} processed. Errors: $errors")
                FileOperationResult.PartialSuccess(successCount, errors.size, errors, copiedPaths, skippedCount, skippedPaths)
            }
            else -> {
                Timber.e("executeCopy: All copy operations failed. Errors: $errors")
                val errorMessage = errors.joinToString("\n")
                FileOperationResult.Failure(
                    error = context.getString(R.string.all_copy_operations_failed, errorMessage),
                    errorRes = R.string.all_copy_operations_failed,
                    formatArgs = listOf(errorMessage)
                )
            }
        }
    }

}

/**
 * Copies [input] into the document tree under [fileName] via a pending `*.temp_copy` document that
 * is renamed only after the last byte, because a process kill runs no cleanup and would otherwise
 * leave a truncated file under the real name that a retry then skips as "already exists".
 * A provider that cannot rename gets the previous direct write.
 *
 * [input] must already be open: no destination document exists until the source is known to be
 * readable, and any failure or cancel after that removes the document again.
 */
internal suspend fun copyIntoSafTree(
    context: Context,
    input: InputStream,
    treeUri: String,
    fileName: String,
    overwrite: Boolean,
    progressCallback: ByteProgressCallback?
): DocumentFile = input.use { source ->
    safWriteMutex.withLock {
        writeIntoSafTree(context, source, treeUri, fileName, overwrite, progressCallback)
    }
}

private suspend fun writeIntoSafTree(
    context: Context,
    source: InputStream,
    treeUri: String,
    fileName: String,
    overwrite: Boolean,
    progressCallback: ByteProgressCallback?
): DocumentFile {
    checkSafConflict(context, treeUri, fileName, overwrite)
    val pending = SafHelper.createPendingChildFile(context, treeUri, TempFileNamingStrategy.getTempPath(fileName))
    val target = pending ?: createDirectSafTarget(context, treeUri, fileName, overwrite)
    var committed = false
    try {
        streamIntoDocument(context, source, target, progressCallback)
        val finished = if (pending != null) {
            checkSafConflict(context, treeUri, fileName, overwrite)
            SafHelper.commitPendingChildFile(context, treeUri, pending, fileName, overwrite)
                ?: throw IOException("Failed to rename pending SAF document to $fileName")
        } else {
            target
        }
        committed = true
        return finished
    } finally {
        if (!committed) {
            Timber.i("copyIntoSafTree: transfer did not finish, partial removed=${target.delete()}")
        }
    }
}

private fun checkSafConflict(context: Context, treeUri: String, fileName: String, overwrite: Boolean) {
    val existing = SafHelper.findChildInTree(context, treeUri, fileName) ?: return
    if (!overwrite) throw FileExistsException(fileName, existing.uri.toString())
    if (existing.isDirectory) throw IOException("SAF destination already has a directory named $fileName")
}

private fun createDirectSafTarget(
    context: Context,
    treeUri: String,
    fileName: String,
    overwrite: Boolean
): DocumentFile {
    val target = if (overwrite) {
        SafHelper.getOrCreateWritableChildFile(context, treeUri, fileName, overwrite = true)
    } else {
        // The helper may return an existing child when overwrite is off. Open only a new document.
        checkSafConflict(context, treeUri, fileName, overwrite = false)
        SafHelper.getTreeRoot(context, treeUri)?.createFile(SafHelper.guessMimeType(fileName), fileName)
    }
    return target ?: throw IOException(safTargetFailure(context, treeUri))
}

private fun safTargetFailure(context: Context, treeUri: String): String {
    val failure = "Failed to create destination SAF document"
    // A folder deleted or unmounted outside the app is the cause the user can act on, so mark it.
    return if (SafHelper.getTreeRoot(context, treeUri) == null) {
        "$failure (${TransferFailureDigest.DESTINATION_UNAVAILABLE_MARKER})"
    } else {
        failure
    }
}

private suspend fun streamIntoDocument(
    context: Context,
    source: InputStream,
    target: DocumentFile,
    progressCallback: ByteProgressCallback?
) {
    val destination = context.contentResolver.openSyncedOutputStream(target.uri, "w")
        ?: throw IOException("Failed to open destination SAF stream")
    destination.use { output ->
        source.copyToWithProgress(output, progressCallback = progressCallback)
    }
}

/**
 * Cancellable replacement for [File.copyTo] (which never checks the coroutine): overwrites
 * [destFile], creating its parent, and never leaves a partial file under its name.
 */
internal suspend fun copyFileCancellable(
    source: File,
    destFile: File,
    progressCallback: ByteProgressCallback?
) {
    writeFileAtomically(destFile) { output ->
        source.inputStream().use { input ->
            input.copyToWithProgress(output, source.length(), progressCallback)
        }
    }
}

private fun openTempSibling(destFile: File): Pair<File, OutputStream> {
    val temp = File(destFile.parentFile, TempFileNamingStrategy.getTempPath(destFile.name))
    return try {
        temp to SyncedFileOutputStream(temp)
    } catch (e: FileNotFoundException) {
        Timber.d(e, "openTempSibling: the folder takes only media names, using one")
        val mediaSafe = File(destFile.parentFile, TempFileNamingStrategy.getMediaSafeTempName(destFile.name))
        mediaSafe to SyncedFileOutputStream(mediaSafe)
    }
}

/**
 * Runs [write] against a `*.temp_copy` sibling of [destFile] and renames it onto [destFile] only
 * after [write] returned. A failure, a cancel or a process kill therefore leaves either the old
 * [destFile] untouched or a recognisable temp file - never a truncated file under the real name.
 * `File.renameTo` replaces an existing [destFile] in one step, so an overwrite has no gap without a file.
 */
internal suspend fun writeFileAtomically(destFile: File, write: suspend (OutputStream) -> Unit) {
    destFile.parentFile?.mkdirs()
    val (temp, stream) = openTempSibling(destFile)
    var committed = false
    try {
        stream.use { output -> write(output) }
        if (!temp.renameTo(destFile)) {
            throw IOException("Failed to move ${temp.name} to ${destFile.name}")
        }
        committed = true
    } finally {
        if (!committed) {
            Timber.i("writeFileAtomically: transfer did not finish, partial removed=${temp.delete()}")
        }
    }
}
