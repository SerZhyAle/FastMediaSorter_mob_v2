package com.sza.fastmediasorter.core.logging

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.debug.StrictModeHelper
import com.sza.fastmediasorter.core.security.PrivateDiagnosticValues
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Utility to package and export application logs for debugging.
 */
object LogExportHelper {

    sealed class ExportResult {
        data object SaveSuccess : ExportResult()
        data object NoLogs : ExportResult()
        data class Error(val message: String) : ExportResult()
    }

    /** Cache folder of the copies cut from an archive when the user left files out of it. */
    const val SELECTION_DIR = "log_selection"

    private const val AUTHORITY_SUFFIX = ".fileprovider"
    private const val MIB = 1024L * 1024L
    private const val ARCHIVE_FILE_CEILING_BYTES = 16 * MIB
    private const val ARCHIVE_HEAD_BYTES = 1 * MIB
    private const val ARCHIVE_TAIL_BYTES = 7 * MIB
    private const val REDACTED_COPY_PREFIX = "redacted_"
    private const val LINE_END = "\n"
    private const val UNREADABLE_MARKER = "\n[Diag] ENTRY UNREADABLE | the rest of this file could not be read\n"

    /**
     * Package all log files into the cache ZIP and return a shareable content:// URI, or null when
     * there are no logs or packaging failed. Performs disk I/O - call off the main thread.
     */
    fun buildLogsZipUri(context: Context, extraFiles: List<File> = emptyList()): Uri? {
        val archive = buildArchive(context, extraFiles) ?: return null
        return shareableUri(context, archive.file)
    }

    /** The content:// URI another app reads [file] through, or null when the provider does not cover it. */
    fun shareableUri(context: Context, file: File): Uri? = try {
        FileProvider.getUriForFile(context, "${context.packageName}$AUTHORITY_SUFFIX", file)
    } catch (e: IllegalArgumentException) {
        Timber.e(e, "LogExportHelper: failed to resolve FileProvider URI for log ZIP")
        null
    }

    /**
     * Package all log files into the cache ZIP and return it with its inventory, or null when there are no
     * logs or packaging failed. Performs disk I/O - call off the main thread.
     */
    fun buildArchive(
        context: Context,
        extraFiles: List<File> = emptyList()
    ): LogArchive? = StrictModeHelper.allowDiskIO {
        try {
            // Extra files sit beside the phone's own set rather than replacing it, and an empty phone
            // log set no longer means an empty zip - a watch report is worth sending on its own.
            //
            // S1806: distinctBy is load-bearing, not tidiness. The set now already contains every
            // watch report in the log directory, and the notification path passes the report it just
            // wrote as an extra - the same file twice would make ZipOutputStream throw on the second
            // entry of that name, losing the whole archive rather than one file.
            val logFiles = (LoggingHelper.getExportableLogFiles(context) + extraFiles)
                .distinctBy { file -> file.absolutePath }
            if (logFiles.isEmpty()) return@allowDiskIO null

            deleteStaleArchives(context.cacheDir)
            val cacheZip = File(context.cacheDir, DiagnosticArchive.fileName())

            val entries = ZipOutputStream(FileOutputStream(cacheZip)).use { zos: ZipOutputStream ->
                writeEntries(zos, logFiles, context)
            }
            LogArchive(cacheZip, entries)
        } catch (e: Exception) {
            Timber.e(e, "LogExportHelper: failed to build ZIP")
            null
        }
    }

    /**
     * S5390: copies [source] to [target] without the [leftOut] entries. The copy is cut from the built zip
     * rather than from the source logs, so it holds exactly the redacted bytes the review showed. The
     * environment summary always stays (DIAGNOSTIC-REPORT rule 1) and gains two count keys, which a reader
     * that does not know them ignores. Performs disk I/O - call off the main thread.
     */
    @Throws(IOException::class)
    fun writeSelection(source: File, target: File, leftOut: List<LogArchiveEntry>) {
        val dropped = leftOut.filterNot { it.name == DiagnosticArchive.ENVIRONMENT_ENTRY }
        val droppedNames = dropped.map { it.name }.toSet()
        val droppedSummary = "user_excluded_files=${dropped.size}$LINE_END" +
            "user_excluded_bytes=${dropped.sumOf { it.sourceBytes }}$LINE_END"
        ZipFile(source).use { zip ->
            ZipOutputStream(BufferedOutputStream(FileOutputStream(target))).use { zos ->
                zip.entries().asSequence()
                    .filterNot { it.name in droppedNames }
                    .forEach { entry ->
                        zos.putNextEntry(ZipEntry(entry.name))
                        zip.getInputStream(entry).use { input -> input.copyTo(zos) }
                        if (entry.name == DiagnosticArchive.ENVIRONMENT_ENTRY) {
                            zos.write(droppedSummary.toByteArray(Charsets.UTF_8))
                        }
                        zos.closeEntry()
                    }
            }
        }
    }

    /**
     * Write all log files as a ZIP directly into a URI chosen by the user (SAF).
     */
    suspend fun writeZipToUri(context: Context, destUri: Uri): ExportResult = withContext(Dispatchers.IO) {
        try {
            val logFiles = LoggingHelper.getExportableLogFiles(context)
            if (logFiles.isEmpty()) return@withContext ExportResult.NoLogs

            context.contentResolver.openOutputStream(destUri)?.use { out ->
                ZipOutputStream(BufferedOutputStream(out)).use { zos -> writeEntries(zos, logFiles, context) }
            } ?: return@withContext ExportResult.Error(context.getString(R.string.save_logs_failed))

            ExportResult.SaveSuccess
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e, "LogExportHelper: failed to write ZIP to URI")
            ExportResult.Error(context.getString(R.string.save_logs_failed))
        }
    }

    /**
     * A file name never repeats across exports, so the previous archive (and the fixed-name one older builds
     * wrote) would otherwise stay in the cache forever.
     */
    private fun deleteStaleArchives(cacheDir: File) {
        File(cacheDir, DiagnosticArchive.LEGACY_FILE_NAME).delete()
        cacheDir.listFiles { file -> DiagnosticArchive.isArchiveName(file.name) }?.forEach { it.delete() }
        File(cacheDir, SELECTION_DIR).deleteRecursively()
    }

    /** The environment summary leads the archive so a reader finds the build facts before any log line. */
    private fun writeEntries(zos: ZipOutputStream, files: List<File>, context: Context): List<LogArchiveEntry> {
        val summary = DiagnosticArchive.environmentSummary(context).toByteArray(Charsets.UTF_8)
        zos.putNextEntry(ZipEntry(DiagnosticArchive.ENVIRONMENT_ENTRY))
        zos.write(summary)
        zos.closeEntry()
        val environment = LogArchiveEntry(
            DiagnosticArchive.ENVIRONMENT_ENTRY,
            summary.size.toLong(),
            LogEntryState.INCLUDED
        )
        return listOf(environment) + files.map { file -> writeEntry(zos, file, context.cacheDir) }
    }

    /**
     * DIAGNOSTIC-REPORT 0.16 item 1: one file that cannot be read is named in the inventory instead of failing
     * the whole archive, and a file that vanished between listing and packing is named instead of skipped.
     * A read that breaks part-way leaves the bytes already packed and a marker after them.
     */
    private fun writeEntry(zos: ZipOutputStream, file: File, scratchDir: File): LogArchiveEntry {
        val sourceBytes = file.length()
        if (!file.isFile || !file.canRead()) {
            Timber.w("LogExportHelper: %s is missing or unreadable, named in the inventory", file.name)
            return LogArchiveEntry(file.name, sourceBytes, LogEntryState.UNREADABLE)
        }
        zos.putNextEntry(ZipEntry(file.name))
        val state = try {
            if (writeRedacted(file, zos, scratchDir)) LogEntryState.TRUNCATED else LogEntryState.INCLUDED
        } catch (e: IOException) {
            Timber.w(e, "LogExportHelper: %s could not be read, packed up to the failure", file.name)
            zos.write(UNREADABLE_MARKER.toByteArray(Charsets.UTF_8))
            LogEntryState.UNREADABLE
        }
        zos.closeEntry()
        return LogArchiveEntry(file.name, sourceBytes, state)
    }

    /**
     * DIAGNOSTIC-REPORT section 10 redacts the exchange account values again at export: a line written before
     * a value became known to [PrivateDiagnosticValues] still carries it. The redacted copy is cut by
     * [writeBounded] afterwards, because section 8 C puts redaction before truncation; with nothing
     * registered the file is packed as it is. Returns true when the entry was truncated.
     */
    internal fun writeRedacted(file: File, out: OutputStream, scratchDir: File): Boolean {
        if (PrivateDiagnosticValues.isEmpty) {
            return writeBounded(file, out)
        }
        val copy = File(scratchDir, REDACTED_COPY_PREFIX + file.name)
        try {
            copy.bufferedWriter().use { writer ->
                file.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        writer.write(PrivateDiagnosticValues.redact(line))
                        writer.write(LINE_END)
                    }
                }
            }
            return writeBounded(copy, out)
        } finally {
            copy.delete()
        }
    }

    /**
     * DIAGNOSTIC-REPORT rule 4, archive size guard: a file above [ceilingBytes] is packed as its
     * head and tail around a `[Diag] LOG TRUNCATED` marker, so the startup context and the recent
     * failure both survive while the entry stays bounded. Returns true when the file was cut.
     */
    internal fun writeBounded(
        file: File,
        out: OutputStream,
        ceilingBytes: Long = ARCHIVE_FILE_CEILING_BYTES,
        headBytes: Long = ARCHIVE_HEAD_BYTES,
        tailBytes: Long = ARCHIVE_TAIL_BYTES
    ): Boolean {
        val length = file.length()
        if (length <= ceilingBytes) {
            FileInputStream(file).use { fis -> fis.copyTo(out) }
            return false
        }
        val dropped = length - headBytes - tailBytes
        RandomAccessFile(file, "r").use { raf ->
            copyRange(raf, 0L, headBytes, out)
            val marker = "\n[Diag] LOG TRUNCATED | dropped_middle_bytes=$dropped" +
                " | kept_head_bytes=$headBytes | kept_tail_bytes=$tailBytes\n"
            out.write(marker.toByteArray(Charsets.UTF_8))
            copyRange(raf, length - tailBytes, tailBytes, out)
        }
        return true
    }

    private fun copyRange(raf: RandomAccessFile, start: Long, count: Long, out: OutputStream) {
        raf.seek(start)
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var remaining = count
        while (remaining > 0) {
            val read = raf.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (read < 0) break
            out.write(buffer, 0, read)
            remaining -= read
        }
    }
}
