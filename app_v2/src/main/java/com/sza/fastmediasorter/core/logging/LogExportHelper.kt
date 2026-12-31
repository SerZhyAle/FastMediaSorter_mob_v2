package com.sza.fastmediasorter.core.logging

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import com.sza.core.diagnostics.DiagnosticBounds
import com.sza.core.diagnostics.DiagnosticEntryState
import com.sza.core.diagnostics.DiagnosticEnvironmentFacts
import com.sza.core.diagnostics.DiagnosticLogSource
import com.sza.core.diagnostics.DiagnosticReportBuilder
import com.sza.fastmediasorter.BuildConfig
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.debug.StrictModeHelper
import com.sza.fastmediasorter.core.security.PrivateDiagnosticValues
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.Date
import java.util.TimeZone
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Utility to package and export application logs for debugging.
 *
 * Keeps collection, consent, FileProvider sharing, stale cache cleanup, and session selection in the
 * host while delegating report building, redaction-before-bounds, and compaction to `core-diagnostics`.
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
    private const val LINE_END = "\n"
    private val INTERNAL_FACTS = DiagnosticEnvironmentFacts(
        appId = "internal",
        appVersion = "1",
        os = "jvm",
        generatedUtc = "1970-01-01T00:00:00Z",
    )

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
        extraFiles: List<File> = emptyList(),
    ): LogArchive? = StrictModeHelper.allowDiskIO {
        try {
            // S1806: distinctBy prevents ZipOutputStream failure when the notification path passes a
            // watch report that is already listed inside LoggingHelper.getExportableLogFiles.
            val logFiles = (LoggingHelper.getExportableLogFiles(context) + extraFiles)
                .distinctBy { file -> file.absolutePath }
            if (logFiles.isEmpty()) return@allowDiskIO null

            deleteStaleArchives(context.cacheDir)
            val now = Date()
            val cacheZip = File(context.cacheDir, DiagnosticArchive.fileName(now = now))

            val entries = BufferedOutputStream(FileOutputStream(cacheZip)).use { out ->
                writeArchive(out, logFiles, context, now = now)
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
                writeArchive(BufferedOutputStream(out), logFiles, context)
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
     * Builds a redacted, bounded DIAGNOSTIC-REPORT 0.17 archive via [DiagnosticReportBuilder.buildZip]
     * and maps its inventory records into host [LogArchiveEntry] items.
     */
    internal fun writeArchive(
        output: OutputStream,
        files: List<File>,
        context: Context,
        now: Date = Date(),
        bounds: DiagnosticBounds = DiagnosticBounds(),
        untrustedPredicate: (File) -> Boolean = { file -> !isAppManagedLog(file, context) },
    ): List<LogArchiveEntry> {
        val uniqueFiles = files
            .distinctBy { it.absolutePath }
            .distinctBy { it.name }
            .filterNot { it.name == DiagnosticArchive.ENVIRONMENT_ENTRY }
        val sources = uniqueFiles.map { file ->
            val sourceBytes = file.length()
            if (!file.isFile || !file.canRead()) {
                Timber.w("LogExportHelper: %s is missing or unreadable, named in the inventory", file.name)
                DiagnosticLogSource.Unreadable(file.name, sourceBytes)
            } else {
                DiagnosticLogSource.Text(
                    name = file.name,
                    sourceBytes = sourceBytes,
                    openReader = { file.bufferedReader(Charsets.UTF_8) },
                    untrustedPreRedaction = untrustedPredicate(file),
                )
            }
        }
        val result = DiagnosticReportBuilder.buildZip(
            output = output,
            product = DiagnosticArchive.PRODUCT,
            versionName = BuildConfig.VERSION_NAME,
            nowEpochMillis = now.time,
            timeZone = TimeZone.getDefault(),
            facts = DiagnosticArchive.environmentFacts(context, now),
            logs = sources,
            bounds = bounds,
            privateValues = PrivateDiagnosticValues.asCoreValues(),
        )
        return result.entries.map { record ->
            LogArchiveEntry(
                name = record.name,
                sourceBytes = record.sourceBytes,
                state = record.state.toHostState(),
            )
        }
    }

    /**
     * Redacts [file] through `core-diagnostics` before applying default entry bounds.
     * Returns true when the entry was compacted.
     */
    internal fun writeRedacted(file: File, out: OutputStream): Boolean =
        writeSingleEntry(file, out, DiagnosticBounds())

    /**
     * Redacts and bounds [file] through `core-diagnostics`, keeping head and tail around the
     * `[Diag] LOG COMPACTED` marker when above [ceilingBytes]. Returns true when compacted.
     */
    internal fun writeBounded(
        file: File,
        out: OutputStream,
        ceilingBytes: Long = DiagnosticReportBuilder.DEFAULT_MAX_ENTRY_BYTES,
        headBytes: Long = DiagnosticReportBuilder.DEFAULT_HEAD_BYTES,
        tailBytes: Long = DiagnosticReportBuilder.DEFAULT_TAIL_BYTES,
    ): Boolean = writeSingleEntry(
        file = file,
        out = out,
        bounds = DiagnosticBounds(
            maxEntryBytes = ceilingBytes,
            headBytes = headBytes,
            tailBytes = tailBytes,
        ),
    )

    private fun writeSingleEntry(file: File, out: OutputStream, bounds: DiagnosticBounds): Boolean {
        val baos = ByteArrayOutputStream()
        val result = DiagnosticReportBuilder.buildZip(
            output = baos,
            product = DiagnosticArchive.PRODUCT,
            facts = INTERNAL_FACTS,
            logs = listOf(
                DiagnosticLogSource.Text(
                    name = file.name,
                    sourceBytes = file.length(),
                    openReader = { file.bufferedReader(Charsets.UTF_8) },
                    untrustedPreRedaction = false,
                ),
            ),
            bounds = bounds,
            privateValues = PrivateDiagnosticValues.asCoreValues(),
        )
        ZipInputStream(ByteArrayInputStream(baos.toByteArray())).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                val matched = entry.name == file.name
                if (matched) {
                    zis.copyTo(out)
                }
                zis.closeEntry()
                entry = if (matched) null else zis.nextEntry
            }
        }
        return result.entries.any { it.name == file.name && it.state == DiagnosticEntryState.COMPACTED }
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

    /** Files written inside the app logs directory are redacted at write time; external extras are untrusted. */
    private fun isAppManagedLog(file: File, context: Context): Boolean {
        val logsDir = LoggingHelper.getLogsDirectory(context)
        return try {
            val dirPath = logsDir.canonicalPath
            val filePath = file.canonicalPath
            filePath.startsWith(dirPath + File.separator) || filePath == dirPath
        } catch (_: IOException) {
            file.absolutePath.startsWith(logsDir.absolutePath + File.separator)
        }
    }

    private fun DiagnosticEntryState.toHostState(): LogEntryState = when (this) {
        DiagnosticEntryState.INCLUDED -> LogEntryState.INCLUDED
        DiagnosticEntryState.COMPACTED -> LogEntryState.TRUNCATED
        DiagnosticEntryState.OMITTED_OVERSIZED_UNTRUSTED,
        DiagnosticEntryState.OMITTED_ARCHIVE_CAP,
        -> LogEntryState.OMITTED
        DiagnosticEntryState.UNREADABLE -> LogEntryState.UNREADABLE
    }
}
