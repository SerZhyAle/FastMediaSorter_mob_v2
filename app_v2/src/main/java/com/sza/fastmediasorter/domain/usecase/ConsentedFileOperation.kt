package com.sza.fastmediasorter.domain.usecase

import android.app.PendingIntent
import android.content.Context
import android.os.Build
import com.sza.fastmediasorter.core.util.deleteFromDisk
import com.sza.fastmediasorter.core.util.filterOnDisk
import com.sza.fastmediasorter.util.image.MediaStoreWriteConsent
import timber.log.Timber
import java.io.File

/*
 * One rule for every operation Android wants the user's word for: after the answer look at the disk, run
 * only what is still there, and report what really happened.
 */

/** What a run without a screen reports for a file another app wrote. */
internal const val DELETE_NEEDS_OPEN_APP =
    "Android asks before another app's file is deleted, and it can ask only while the app is open"

/** Runs [operation], asking through [askConsent] when Android guards a file another app wrote. */
suspend fun FileOperationUseCase.executeWithConsent(
    operation: FileOperation,
    askConsent: suspend (PendingIntent) -> Boolean,
): FileOperationResult = runWithConsent(operation, askConsent) { execute(it) }

/** The rest of [executeWithConsent] for a screen that ran the operation itself and saw [onDisk] before it. */
suspend fun FileOperationUseCase.finishWithConsent(
    operation: FileOperation,
    onDisk: List<File>,
    first: FileOperationResult,
    askConsent: suspend (PendingIntent) -> Boolean,
): FileOperationResult = settleAfterConsent(operation, onDisk, first, askConsent) { execute(it) }

/** Removes the copies a refused move had made, so that a "no" leaves the target as it was. */
suspend fun FileOperationUseCase.discardCopies(copies: List<String>) = removeCopies(copies) { execute(it) }

/** The sources of a move or delete that are on disk now; only their disappearance proves a step was done. */
suspend fun FileOperation.sourcesOnDisk(): List<File> = sources().filterOnDisk()

internal suspend fun runWithConsent(
    operation: FileOperation,
    askConsent: suspend (PendingIntent) -> Boolean,
    run: suspend (FileOperation) -> FileOperationResult,
): FileOperationResult {
    val onDisk = operation.sourcesOnDisk()
    return settleAfterConsent(operation, onDisk, run(operation), askConsent, run)
}

private suspend fun settleAfterConsent(
    operation: FileOperation,
    onDisk: List<File>,
    first: FileOperationResult,
    askConsent: suspend (PendingIntent) -> Boolean,
    run: suspend (FileOperation) -> FileOperationResult,
): FileOperationResult {
    var result = first
    var attempted = operation.sources()
    var outstanding = onDisk.size
    var asking = true
    var intoSystemTrash = false
    while (asking && result is FileOperationResult.PermissionRequired) {
        asking = askConsent(result.pendingIntent)
        if (asking) {
            intoSystemTrash = intoSystemTrash || result.toSystemTrash
            attempted = operation.sources() - onDisk.gone().toSet()
            result = runOnly(operation, attempted, run)
            val left = onDisk.filterOnDisk().size
            // Android 10 grants one file per question, so it asks again for as long as each answer gets further.
            asking = left < outstanding
            outstanding = left
        }
    }
    val last = result
    return if (last is FileOperationResult.PermissionRequired) {
        removeCopies(last.copies, run)
        last.stoppedReport(operation, onDisk.gone(), intoSystemTrash)
    } else {
        last.including(operation, operation.sources() - attempted.toSet(), intoSystemTrash)
    }
}

private suspend fun runOnly(
    operation: FileOperation,
    left: List<File>,
    run: suspend (FileOperation) -> FileOperationResult,
): FileOperationResult = if (left.isEmpty() && operation.sources().isNotEmpty()) {
    FileOperationResult.Success(0, operation)
} else {
    run(operation.only(left))
}

private suspend fun FileOperationResult.PermissionRequired.stoppedReport(
    operation: FileOperation,
    done: List<File>,
    intoSystemTrash: Boolean,
): FileOperationResult {
    if (done.isEmpty()) return this
    val left = operation.sources() - done.toSet()
    return FileOperationResult.PartialSuccess(
        processedCount = done.size,
        failedCount = left.size,
        errors = left.map { "${it.name}: permission was not granted" },
        deletedPaths = operation.reportedPaths(done),
        softDeleteFallbackPaths = operation.goneForGood(done, intoSystemTrash),
        systemTrashPaths = operation.inSystemTrash(done, intoSystemTrash),
    )
}

private suspend fun FileOperationResult.including(
    operation: FileOperation,
    done: List<File>,
    intoSystemTrash: Boolean,
): FileOperationResult {
    if (done.isEmpty()) return this
    val paths = operation.reportedPaths(done)
    val forGood = operation.goneForGood(done, intoSystemTrash)
    val systemTrash = operation.inSystemTrash(done, intoSystemTrash)
    return when (this) {
        is FileOperationResult.Success -> copy(
            processedCount = processedCount + done.size,
            operation = operation,
            copiedFilePaths = paths + copiedFilePaths,
            softDeleteFallbackPaths = forGood + softDeleteFallbackPaths,
            systemTrashPaths = systemTrash + systemTrashPaths,
        )
        is FileOperationResult.PartialSuccess -> copy(
            processedCount = processedCount + done.size,
            deletedPaths = paths + deletedPaths,
            softDeleteFallbackPaths = forGood + softDeleteFallbackPaths,
            systemTrashPaths = systemTrash + systemTrashPaths,
        )
        is FileOperationResult.Failure -> FileOperationResult.PartialSuccess(
            processedCount = done.size,
            failedCount = operation.sources().size - done.size,
            errors = listOf(error),
            deletedPaths = paths,
            softDeleteFallbackPaths = forGood,
            firstThrowable = firstThrowable,
            systemTrashPaths = systemTrash,
        )
        else -> this
    }
}

private fun FileOperation.sources(): List<File> = when (this) {
    is FileOperation.Move -> sources
    is FileOperation.Delete -> files
    else -> emptyList()
}

private fun FileOperation.only(left: List<File>): FileOperation = when (this) {
    is FileOperation.Move -> copy(sources = left)
    is FileOperation.Delete -> copy(files = left)
    else -> this
}

// A move reports where the files are now, which is what Undo moves back; a delete reports what it removed.
private suspend fun FileOperation.reportedPaths(done: List<File>): List<String> = if (this is FileOperation.Move) {
    done.map { File(destination, it.name) }.filterOnDisk().map { it.absolutePath }
} else {
    done.map { it.absolutePath }
}

// Android's own delete leaves nothing in the trash, whatever the operation asked for.
private fun FileOperation.goneForGood(done: List<File>, intoSystemTrash: Boolean): List<String> =
    if (this is FileOperation.Delete && softDelete && !intoSystemTrash) done.map { it.absolutePath } else emptyList()

private fun FileOperation.inSystemTrash(done: List<File>, intoSystemTrash: Boolean): List<String> =
    if (this is FileOperation.Delete && intoSystemTrash) done.map { it.absolutePath } else emptyList()

/** What a delete put into Android's own trash, where this app's Undo cannot reach it. */
val FileOperationResult.filesInSystemTrash: List<String>
    get() = when (this) {
        is FileOperationResult.Success -> systemTrashPaths
        is FileOperationResult.PartialSuccess -> systemTrashPaths
        else -> emptyList()
    }

private suspend fun List<File>.gone(): List<File> = this - filterOnDisk().toSet()

private suspend fun removeCopies(
    copies: List<String>,
    run: suspend (FileOperation) -> FileOperationResult,
) {
    val (remote, local) = copies.partition { it.contains("://") || it.startsWith("content:") }
    deleteFromDisk(local).forEach { Timber.w("A copy of a refused move stays behind: %s", it) }
    if (remote.isNotEmpty()) {
        run(FileOperation.Delete(remote.map(::schemeFile), softDelete = false))
    }
}

// java.io.File collapses the "//" of a scheme path.
private fun schemeFile(address: String): File = object : File(address) {
    override fun getPath(): String = address
    override fun getAbsolutePath(): String = address
}

/** One system question for every file a batch was refused, instead of one for the first file only. */
internal fun List<FileOperationUseCase.BatchDeletePermissionRequiredException>.combined(
    context: Context,
): FileOperationUseCase.BatchDeletePermissionRequiredException =
    if (size > 1 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        val uris = flatMap { it.uris }
        val toSystemTrash = first().toSystemTrash
        FileOperationUseCase.BatchDeletePermissionRequiredException(
            MediaStoreWriteConsent.removalRequest(context.contentResolver, uris, toSystemTrash),
            uris,
            flatMap { it.copies },
            toSystemTrash,
        )
    } else {
        first()
    }
