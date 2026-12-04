package com.sza.fastmediasorter.ui.share.helpers

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.InputStream
import java.io.OutputStream

/** Why a shared stream was not taken. */
enum class ShareSkipReason { TOO_LARGE, TOO_MANY, REFUSED_SOURCE, UNREADABLE }

data class ShareStagingResult(val files: List<File>, val skipped: Map<ShareSkipReason, Int>)

private sealed interface StageOutcome {
    data class Staged(val file: File) : StageOutcome
    data class Skipped(val reason: ShareSkipReason) : StageOutcome
}

private data class SharedMetadata(val displayName: String?, val declaredSize: Long)

/**
 * S5123: copies another app's streams into this share's own [stagingDirectory] within [limits].
 * Every refusal is counted and returned, so the receiver can name what it did not take.
 *
 * [privateDirectories] are refused as `file://` sources: this process can read them and the sender
 * cannot, so copying one out would hand the sender's choice of our own data to a destination.
 */
class SharedPayloadStagingManager(
    private val contentResolver: ContentResolver,
    private val stagingDirectory: File,
    private val privateDirectories: List<File>,
    private val ioDispatcher: CoroutineDispatcher,
    private val limits: ShareStagingLimits = ShareStagingLimits(),
) {

    suspend fun stage(uris: List<Uri>): ShareStagingResult = withContext(ioDispatcher) {
        stagingDirectory.mkdirs()
        val files = mutableListOf<File>()
        val skipped = mutableMapOf<ShareSkipReason, Int>()
        var stagedBytes = 0L
        var completed = false
        try {
            uris.forEach { uri ->
                ensureActive()
                val outcome = if (files.size >= limits.maxItems) {
                    StageOutcome.Skipped(ShareSkipReason.TOO_MANY)
                } else {
                    stageOne(uri, allowance(stagedBytes))
                }
                when (outcome) {
                    is StageOutcome.Staged -> {
                        files += outcome.file
                        stagedBytes += outcome.file.length()
                    }
                    is StageOutcome.Skipped -> skipped[outcome.reason] = (skipped[outcome.reason] ?: 0) + 1
                }
            }
            completed = true
        } finally {
            // The host only learns of the files from the return value, so a cancelled run removes its own.
            if (!completed) {
                files.forEach { it.delete() }
                stagingDirectory.delete()
            }
        }
        Timber.i("SharedPayloadStagingManager: staged=%d skipped=%s", files.size, skipped)
        ShareStagingResult(files, skipped)
    }

    /** Writes [text] as one more staged file; the name is cleaned like a provider name. */
    suspend fun stageText(text: String, name: String): File = withContext(ioDispatcher) {
        stagingDirectory.mkdirs()
        newTarget(name).apply { writeText(text) }
    }

    private fun allowance(stagedBytes: Long): Long = minOf(
        limits.maxTotalBytes - stagedBytes,
        stagingDirectory.usableSpace - limits.freeSpaceReserveBytes,
    ).coerceAtLeast(0L)

    private suspend fun stageOne(uri: Uri, allowedBytes: Long): StageOutcome = runCatching {
        if (isAcceptedSource(uri)) {
            copyToStaging(uri, allowedBytes)
        } else {
            StageOutcome.Skipped(ShareSkipReason.REFUSED_SOURCE)
        }
    }.onFailure {
        it.rethrowIfCancellation()
        Timber.w(it, "SharedPayloadStagingManager: shared stream not staged")
    }.getOrDefault(StageOutcome.Skipped(ShareSkipReason.UNREADABLE))

    private suspend fun copyToStaging(uri: Uri, allowedBytes: Long): StageOutcome {
        val metadata = queryMetadata(uri)
        // A declared size over the bound is refused before a byte is written; the copy re-checks it.
        if (metadata.declaredSize > allowedBytes) return StageOutcome.Skipped(ShareSkipReason.TOO_LARGE)
        val fileName = uri.lastPathSegment.takeIf { uri.scheme == ContentResolver.SCHEME_FILE }
        val target = newTarget(metadata.displayName ?: fileName)
        var staged = false
        try {
            val withinBound = contentResolver.openInputStream(uri)?.use { source ->
                target.outputStream().use { sink -> copyWithinBound(source, sink, allowedBytes) }
            }
            val outcome = when {
                withinBound == false -> StageOutcome.Skipped(ShareSkipReason.TOO_LARGE)
                target.length() == 0L -> StageOutcome.Skipped(ShareSkipReason.UNREADABLE)
                else -> StageOutcome.Staged(target)
            }
            staged = outcome is StageOutcome.Staged
            return outcome
        } finally {
            // A refused, failed or cancelled copy must not stay in the cache as a truncated file.
            if (!staged) target.delete()
        }
    }

    private fun isAcceptedSource(uri: Uri): Boolean = when (uri.scheme) {
        ContentResolver.SCHEME_CONTENT -> true
        ContentResolver.SCHEME_FILE -> uri.path?.let { !isPrivate(File(it)) } == true
        else -> false
    }

    private fun isPrivate(file: File): Boolean {
        val path = file.canonicalPath
        return privateDirectories.any { directory ->
            val root = directory.canonicalPath
            path == root || path.startsWith(root + File.separator)
        }
    }

    private fun queryMetadata(uri: Uri): SharedMetadata = runCatching {
        val projection = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            // By name, not by position: a foreign provider may ignore the projection order.
            val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
            SharedMetadata(
                displayName = if (nameIndex >= 0) cursor.getString(nameIndex) else null,
                declaredSize = if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) cursor.getLong(sizeIndex) else 0L,
            )
        }
    }.onFailure {
        Timber.w(it, "SharedPayloadStagingManager: metadata query failed")
    }.getOrNull() ?: SharedMetadata(displayName = null, declaredSize = 0L)

    private fun newTarget(rawName: String?): File {
        val safe = SharedFileNaming.sanitize(rawName, fallback = "shared_${System.currentTimeMillis()}")
        return File(stagingDirectory, SharedFileNaming.unique(safe) { File(stagingDirectory, it).exists() })
    }
}

/** Copies [source] into [sink]; false as soon as the stream proves longer than [allowedBytes]. */
internal suspend fun copyWithinBound(source: InputStream, sink: OutputStream, allowedBytes: Long): Boolean {
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    var total = 0L
    var read = source.read(buffer)
    while (read >= 0 && total + read <= allowedBytes) {
        currentCoroutineContext().ensureActive()
        sink.write(buffer, 0, read)
        total += read
        read = source.read(buffer)
    }
    return read < 0
}
