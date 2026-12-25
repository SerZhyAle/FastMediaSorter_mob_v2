package com.sza.fastmediasorter.domain.transfer

import android.content.Context
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.util.PathUtils
import com.sza.fastmediasorter.domain.model.WatchFilesException
import com.sza.fastmediasorter.domain.repository.WearFileTransferRepository
import com.sza.fastmediasorter.domain.usecase.ByteProgressCallback
import com.sza.fastmediasorter.domain.usecase.FileOperation
import com.sza.fastmediasorter.domain.usecase.FileOperationResult
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/** Runs one ordinary copy whose sources are all on this phone. */
internal typealias PhoneCopy = suspend (FileOperation.Copy, ByteProgressCallback?) -> FileOperationResult

/**
 * Copies files that are still on the watch: each one becomes a phone file first, and the ordinary copy
 * then carries it to the destination, so a network share or a cloud folder needs no code of its own.
 *
 * One file at a time, because a whole selection staged at once could fill the phone's storage.
 */
internal class WatchSourceCopyOperation(
    private val context: Context,
    private val transferRepository: WearFileTransferRepository
) {

    fun handles(operation: FileOperation): Boolean = when (operation) {
        is FileOperation.Copy -> operation.sources.any { it.isOnWatch() }
        is FileOperation.Move -> operation.sources.any { it.isOnWatch() }
        // The watch branch of the use case already refuses these two in words.
        is FileOperation.Delete, is FileOperation.Rename -> false
    }

    suspend fun execute(
        operation: FileOperation,
        progressCallback: ByteProgressCallback?,
        copyOnPhone: PhoneCopy
    ): FileOperationResult {
        val copy = (operation as? FileOperation.Copy)
            ?.takeUnless { PathUtils.fileMatchesProtocol(it.destination.path, "wear") }
        return if (copy == null) {
            // A move would have to delete on the watch, which the protocol cannot ask for.
            FileOperationResult.Failure(
                error = context.getString(R.string.wear_watch_operation_unsupported),
                errorRes = R.string.wear_watch_operation_unsupported
            )
        } else {
            copyOneByOne(copy, progressCallback, copyOnPhone)
        }
    }

    private suspend fun copyOneByOne(
        operation: FileOperation.Copy,
        progressCallback: ByteProgressCallback?,
        copyOnPhone: PhoneCopy
    ): FileOperationResult {
        val stagingDir = File(File(context.cacheDir, STAGING_DIRECTORY), UUID.randomUUID().toString())
        val tally = WatchCopyTally()
        try {
            operation.sources.forEachIndexed { index, source ->
                if (tally.isStopped) return@forEachIndexed
                progressCallback?.onFileStarted(index + 1, source.name, operation.sources.size)
                val lost = tally.lostLink?.takeIf { source.isOnWatch() }
                val result = if (lost != null) {
                    // The watch is gone: asking for each remaining file would only wait out the timeout again.
                    refusal(source, lost)
                } else {
                    copyOne(operation, source, File(stagingDir, index.toString()), progressCallback, copyOnPhone)
                }
                tally.add(source.name, result)
            }
        } finally {
            withContext(NonCancellable) { stagingDir.deleteRecursively() }
        }
        return tally.toResult(operation)
    }

    private suspend fun copyOne(
        operation: FileOperation.Copy,
        source: File,
        slot: File,
        progressCallback: ByteProgressCallback?,
        copyOnPhone: PhoneCopy
    ): FileOperationResult {
        val bytesOnly = progressCallback?.let { WithoutFileCounter(it) }
        return try {
            val phoneFile = if (source.isOnWatch()) {
                slot.mkdirs()
                File(slot, source.name).also { staged ->
                    transferRepository.fetchFromWatch(source.path, staged) { received, total ->
                        progressCallback?.onProgress(received, total, 0L)
                    }
                }
            } else {
                source
            }
            copyOnPhone(operation.copy(sources = listOf(phoneFile)), bytesOnly)
        } catch (e: WatchFilesException) {
            refusal(source, e)
        } finally {
            slot.deleteRecursively()
        }
    }

    private fun refusal(source: File, cause: WatchFilesException) = FileOperationResult.Failure(
        error = "${source.name}: ${context.getString(cause.reason.messageRes)}",
        firstThrowable = cause
    )

    private fun File.isOnWatch(): Boolean = WatchFilePath.isWatchFile(path)

    /** The inner copy always sees one file, so its own "1 of 1" would overwrite the batch's counter. */
    private class WithoutFileCounter(
        private val callback: ByteProgressCallback
    ) : ByteProgressCallback by callback {
        override suspend fun onFileStarted(index: Int, fileName: String, total: Int) = Unit
    }

    private companion object {
        const val STAGING_DIRECTORY = "watch_copy"
    }
}

/** Adds the per-file results up to the one result a batch reports. */
private class WatchCopyTally {
    private var processed = 0
    private var skipped = 0
    private val copiedPaths = mutableListOf<String>()
    private val skippedPaths = mutableListOf<String>()
    private val errors = mutableListOf<String>()
    private var firstThrowable: Throwable? = null
    private var interruption: FileOperationResult? = null

    var lostLink: WatchFilesException? = null
        private set

    /** The destination asked for a sign-in or a consent, which the user has to answer before anything else. */
    val isStopped: Boolean get() = interruption != null

    fun add(name: String, result: FileOperationResult) {
        when (result) {
            is FileOperationResult.Success -> {
                processed += result.processedCount
                skipped += result.skippedCount
                copiedPaths += result.copiedFilePaths
                skippedPaths += result.skippedPaths
            }
            is FileOperationResult.PartialSuccess -> {
                processed += result.processedCount
                skipped += result.skippedCount
                skippedPaths += result.skippedPaths
                fail(result.errors.ifEmpty { listOf(name) }, result.firstThrowable)
            }
            is FileOperationResult.Failure -> fail(listOf(result.error), result.firstThrowable)
            is FileOperationResult.AuthenticationRequired,
            is FileOperationResult.PermissionRequired -> interruption = result
        }
    }

    private fun fail(messages: List<String>, cause: Throwable?) {
        errors += messages
        firstThrowable = firstThrowable ?: cause
        lostLink = lostLink ?: (cause as? WatchFilesException)?.takeIf { it.reason.isLinkLost }
    }

    fun toResult(operation: FileOperation.Copy): FileOperationResult = interruption ?: when {
        errors.isEmpty() -> FileOperationResult.Success(
            processedCount = processed,
            operation = operation,
            copiedFilePaths = copiedPaths,
            skippedCount = skipped,
            skippedPaths = skippedPaths
        )
        processed == 0 && skipped == 0 ->
            FileOperationResult.Failure(error = errors.joinToString("\n"), firstThrowable = firstThrowable)
        else -> FileOperationResult.PartialSuccess(
            processedCount = processed,
            failedCount = errors.size,
            errors = errors,
            skippedCount = skipped,
            skippedPaths = skippedPaths,
            firstThrowable = firstThrowable
        )
    }
}
