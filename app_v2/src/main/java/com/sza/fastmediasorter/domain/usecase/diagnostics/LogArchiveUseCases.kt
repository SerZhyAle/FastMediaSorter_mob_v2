package com.sza.fastmediasorter.domain.usecase.diagnostics

import android.content.Context
import android.net.Uri
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.core.logging.LogArchive
import com.sza.fastmediasorter.core.logging.LogExportHelper
import com.sza.fastmediasorter.core.logging.LoggingHelper
import com.sza.fastmediasorter.data.transfer.openSyncedOutputStream
import com.sza.fastmediasorter.domain.model.diagnostics.LogArchiveBuildResult
import com.sza.fastmediasorter.domain.model.diagnostics.LogEntryPreview
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipFile
import javax.inject.Inject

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
                LogArchiveBuildResult.Built(
                    archive = archive,
                    uri = LogExportHelper.shareableUri(context, archive.file),
                    archiveBytes = archive.file.length(),
                )
            }
        }
    }
}

/**
 * S5390: the copy that leaves when the user left files out, or null when it could not be written. Every
 * selection gets its own folder, because an app already handed an earlier copy may still be reading it.
 */
class SelectLogArchiveUseCase @Inject constructor(
    @param:ApplicationContext private val context: Context,
    @IoDispatcher private val io: CoroutineDispatcher,
) {
    suspend operator fun invoke(full: LogArchive, leftOut: Set<String>): LogArchiveBuildResult.Built? =
        withContext(io) {
            val folder = File(context.cacheDir, "${LogExportHelper.SELECTION_DIR}/${System.nanoTime()}")
            val target = File(folder, full.file.name)
            try {
                folder.mkdirs()
                val (dropped, kept) = full.entries.partition { it.name in leftOut }
                LogExportHelper.writeSelection(full.file, target, dropped)
                LogArchiveBuildResult.Built(
                    archive = LogArchive(target, kept),
                    uri = LogExportHelper.shareableUri(context, target),
                    archiveBytes = target.length(),
                )
            } catch (e: IOException) {
                Timber.w(e, "SelectLogArchiveUseCase: the selected copy could not be written")
                target.delete()
                null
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

/** S5133: deletes the temporary archive and its selected copies when the review ends without a handoff. */
class DiscardLogArchiveUseCase @Inject constructor(
    @IoDispatcher private val io: CoroutineDispatcher,
) {
    suspend operator fun invoke(archive: File) {
        withContext(io) {
            if (archive.exists() && !archive.delete()) {
                Timber.w("DiscardLogArchiveUseCase: the temporary archive could not be deleted")
            }
            val selections = File(archive.parentFile, LogExportHelper.SELECTION_DIR)
            if (selections.exists() && !selections.deleteRecursively()) {
                Timber.w("DiscardLogArchiveUseCase: a selected copy could not be deleted")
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
            val out = context.contentResolver.openSyncedOutputStream(destination, "wt")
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
