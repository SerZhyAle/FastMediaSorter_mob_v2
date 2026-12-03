package com.sza.fastmediasorter.domain.usecase.diagnostics

import android.content.Context
import android.net.Uri
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.core.logging.LogArchive
import com.sza.fastmediasorter.core.logging.LogExportHelper
import com.sza.fastmediasorter.core.logging.LoggingHelper
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipFile
import javax.inject.Inject

/** Outcome of packing the log set for the pre-send review; an empty set and a failed build stay apart. */
sealed interface LogArchiveBuildResult {
    /** [uri] is the content:// address another app reads the archive through; null sends text only. */
    data class Built(val archive: LogArchive, val uri: Uri?) : LogArchiveBuildResult
    data object NoLogs : LogArchiveBuildResult
    data object Failed : LogArchiveBuildResult
}

/** The text of one archive entry; [partial] says only its end is shown. */
data class LogEntryPreview(val text: String, val partial: Boolean)

/** S5133: packs the log archive the review screen shows and hands off, off the main thread. */
class BuildLogArchiveUseCase @Inject constructor(
    @param:ApplicationContext private val context: Context,
    @IoDispatcher private val io: CoroutineDispatcher,
) {
    suspend operator fun invoke(): LogArchiveBuildResult = withContext(io) {
        if (LoggingHelper.getExportableLogFiles(context).isEmpty()) {
            LogArchiveBuildResult.NoLogs
        } else {
            val archive = LogExportHelper.buildArchive(context)
            if (archive == null) {
                LogArchiveBuildResult.Failed
            } else {
                LogArchiveBuildResult.Built(archive, LogExportHelper.shareableUri(context, archive.file))
            }
        }
    }
}

/**
 * S5133: reads one entry back from the built zip rather than from the source log, so the preview shows the
 * redacted and truncated bytes that will actually leave the device. Only the end of a long entry is
 * returned, because the recent lines are the ones a reader checks.
 */
class ReadLogEntryPreviewUseCase @Inject constructor(
    @IoDispatcher private val io: CoroutineDispatcher,
) {
    suspend operator fun invoke(archive: File, entryName: String): LogEntryPreview? = withContext(io) {
        try {
            ZipFile(archive).use { zip ->
                zip.getEntry(entryName)?.let { entry -> zip.getInputStream(entry).use(::readTail) }
            }
        } catch (e: IOException) {
            // ZipException included: a copy deleted or cut short underneath the review reads as no preview.
            Timber.w(e, "ReadLogEntryPreviewUseCase: entry could not be read")
            null
        }
    }

    private fun readTail(input: InputStream): LogEntryPreview {
        val ring = ByteArray(PREVIEW_LIMIT_BYTES)
        val chunk = ByteArray(DEFAULT_BUFFER_SIZE)
        var total = 0L
        var read = input.read(chunk)
        while (read >= 0) {
            for (index in 0 until read) {
                ring[((total + index) % PREVIEW_LIMIT_BYTES).toInt()] = chunk[index]
            }
            total += read
            read = input.read(chunk)
        }
        if (total <= PREVIEW_LIMIT_BYTES) {
            return LogEntryPreview(String(ring, 0, total.toInt(), Charsets.UTF_8), partial = false)
        }
        val start = (total % PREVIEW_LIMIT_BYTES).toInt()
        val tail = ring.copyOfRange(start, PREVIEW_LIMIT_BYTES) + ring.copyOfRange(0, start)
        // The cut lands mid-line and may land mid-character; the first whole line is where reading starts.
        val text = String(tail, Charsets.UTF_8)
        return LogEntryPreview(text.substringAfter('\n', text), partial = true)
    }

    private companion object {
        const val PREVIEW_LIMIT_BYTES = 32 * 1024
    }
}

/** S5133: deletes the temporary archive copy when the review ends without a handoff. */
class DiscardLogArchiveUseCase @Inject constructor(
    @IoDispatcher private val io: CoroutineDispatcher,
) {
    suspend operator fun invoke(archive: File) {
        withContext(io) {
            if (archive.exists() && !archive.delete()) {
                Timber.w("DiscardLogArchiveUseCase: the temporary archive could not be deleted")
            }
        }
    }
}

/** S5133: the last rung of the ladder - copies the built archive into the document the user picked. */
class SaveLogArchiveToDocumentUseCase @Inject constructor(
    @param:ApplicationContext private val context: Context,
    @IoDispatcher private val io: CoroutineDispatcher,
) {
    suspend operator fun invoke(archive: File, destination: Uri): Boolean = withContext(io) {
        try {
            val out = context.contentResolver.openOutputStream(destination)
            out?.use { stream -> archive.inputStream().use { input -> input.copyTo(stream) } }
            out != null
        } catch (e: IOException) {
            Timber.e(e, "SaveLogArchiveToDocumentUseCase: the archive could not be written to the document")
            false
        } catch (e: SecurityException) {
            Timber.e(e, "SaveLogArchiveToDocumentUseCase: the document refused the write")
            false
        }
    }
}
