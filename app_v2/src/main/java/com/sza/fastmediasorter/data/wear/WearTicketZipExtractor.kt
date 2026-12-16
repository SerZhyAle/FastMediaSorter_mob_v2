package com.sza.fastmediasorter.data.wear

import com.google.gson.Gson
import com.sza.fastmediasorter.domain.model.WEAR_FILE_TRANSFER_MAX_BYTES
import com.sza.fastmediasorter.domain.model.WearTicketMetaParseResult
import com.sza.fastmediasorter.domain.model.WearTicketSubmitCodec
import com.sza.fastmediasorter.domain.model.WearTicketSubmitMeta
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream

/** Outcome of extracting a watch debug ticket ZIP bundle into a scratch directory. */
sealed interface WearTicketZipExtractResult {
    data class Extracted(
        val meta: WearTicketSubmitMeta,
        val logFile: File,
        val voiceFile: File
    ) : WearTicketZipExtractResult

    data class Invalid(val reason: String) : WearTicketZipExtractResult
}

/**
 * FMSAND-5642: extracts a watch ticket ZIP stream with entry allowlist, path-traversal checks,
 * and strict per-entry and total byte ceilings.
 */
object WearTicketZipExtractor {

    const val MAX_META_BYTES: Long = 16L * 1024L
    const val MAX_LOG_BYTES: Long = 512L * 1024L
    const val MAX_TOTAL_BYTES: Long = WEAR_FILE_TRANSFER_MAX_BYTES

    const val REASON_MALFORMED: String = "malformed"
    const val REASON_UNSUPPORTED: String = "unsupported_version"
    const val REASON_TOO_LARGE: String = "too_large"
    const val REASON_MISSING_VOICE: String = "missing_voice"
    const val REASON_MISSING_LOG: String = "missing_log"

    private const val BUFFER_SIZE = 16 * 1024

    private val ALLOWED_ENTRIES = setOf(
        WearTicketSubmitMeta.META_ENTRY,
        WearTicketSubmitMeta.LOG_ENTRY,
        WearTicketSubmitMeta.DEFAULT_VOICE_ENTRY
    )

    fun extract(
        input: InputStream,
        targetDir: File,
        gson: Gson
    ): WearTicketZipExtractResult {
        targetDir.mkdirs()
        val state = ExtractState()
        ZipInputStream(input).use { zip ->
            var entry: ZipEntry? = zip.nextEntry
            while (entry != null && state.failureReason == null) {
                if (!entry.isDirectory) {
                    processEntry(zip, entry.name, targetDir, state)
                }
                zip.closeEntry()
                entry = if (state.failureReason == null) zip.nextEntry else null
            }
        }
        return state.failureReason?.let(WearTicketZipExtractResult::Invalid)
            ?: validateExtracted(state.metaBytes, state.logFile, state.voiceFile, gson)
    }

    private fun processEntry(
        zip: ZipInputStream,
        name: String,
        targetDir: File,
        state: ExtractState
    ) {
        if (!isAllowedEntryName(name)) {
            state.failureReason = REASON_MALFORMED
            return
        }
        val remainingTotal = (MAX_TOTAL_BYTES - state.totalBytes).coerceAtLeast(0L)
        val limit = minOf(capForEntry(name), remainingTotal)
        val copied = copyEntry(zip, name, targetDir, limit)
        if (copied == null) {
            state.failureReason = REASON_TOO_LARGE
            return
        }
        state.totalBytes += copied.bytesWritten
        when (name) {
            WearTicketSubmitMeta.META_ENTRY -> state.metaBytes = copied.inMemoryBytes
            WearTicketSubmitMeta.LOG_ENTRY -> state.logFile = copied.file
            WearTicketSubmitMeta.DEFAULT_VOICE_ENTRY -> state.voiceFile = copied.file
        }
    }

    private fun validateExtracted(
        metaBytes: ByteArray?,
        logFile: File?,
        voiceFile: File?,
        gson: Gson
    ): WearTicketZipExtractResult {
        val rawMeta = metaBytes?.toString(Charsets.UTF_8)
        val parsed = rawMeta?.let { WearTicketSubmitCodec.parseMeta(it, gson) }
        return when {
            parsed == null || parsed is WearTicketMetaParseResult.Malformed ->
                WearTicketZipExtractResult.Invalid(REASON_MALFORMED)
            parsed is WearTicketMetaParseResult.UnsupportedVersion ->
                WearTicketZipExtractResult.Invalid(REASON_UNSUPPORTED)
            logFile == null || !logFile.isFile ->
                WearTicketZipExtractResult.Invalid(REASON_MISSING_LOG)
            voiceFile == null || !voiceFile.isFile || voiceFile.length() <= 0L ->
                WearTicketZipExtractResult.Invalid(REASON_MISSING_VOICE)
            parsed is WearTicketMetaParseResult.Parsed ->
                WearTicketZipExtractResult.Extracted(meta = parsed.meta, logFile = logFile, voiceFile = voiceFile)
            else -> WearTicketZipExtractResult.Invalid(REASON_MALFORMED)
        }
    }

    private fun isAllowedEntryName(name: String): Boolean =
        name in ALLOWED_ENTRIES && !name.contains('/') && !name.contains('\\') && !name.contains("..")

    private fun capForEntry(name: String): Long = when (name) {
        WearTicketSubmitMeta.META_ENTRY -> MAX_META_BYTES
        WearTicketSubmitMeta.LOG_ENTRY -> MAX_LOG_BYTES
        else -> MAX_TOTAL_BYTES
    }

    private fun copyEntry(
        zip: ZipInputStream,
        name: String,
        targetDir: File,
        maxBytes: Long
    ): CopiedEntry? {
        val buffer = ByteArray(BUFFER_SIZE)
        var written = 0L
        return if (name == WearTicketSubmitMeta.META_ENTRY) {
            val out = ByteArrayOutputStream()
            var read = zip.read(buffer)
            var exceeded = false
            while (read >= 0 && !exceeded) {
                written += read
                if (written > maxBytes) {
                    exceeded = true
                } else {
                    out.write(buffer, 0, read)
                    read = zip.read(buffer)
                }
            }
            if (exceeded) null else CopiedEntry(written, out.toByteArray(), file = null)
        } else {
            val file = File(targetDir, name)
            var exceeded = false
            file.outputStream().use { out ->
                var read = zip.read(buffer)
                while (read >= 0 && !exceeded) {
                    written += read
                    if (written > maxBytes) {
                        exceeded = true
                    } else {
                        out.write(buffer, 0, read)
                        read = zip.read(buffer)
                    }
                }
            }
            if (exceeded) {
                file.delete()
                null
            } else {
                CopiedEntry(written, inMemoryBytes = null, file = file)
            }
        }
    }

    private class ExtractState(
        var totalBytes: Long = 0L,
        var metaBytes: ByteArray? = null,
        var logFile: File? = null,
        var voiceFile: File? = null,
        var failureReason: String? = null
    )

    private data class CopiedEntry(
        val bytesWritten: Long,
        val inMemoryBytes: ByteArray?,
        val file: File?
    )
}
