package com.sza.fastmediasorter.data.wear

import com.google.gson.Gson
import com.sza.fastmediasorter.domain.model.WearTicketSubmitMeta
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class WearTicketZipExtractorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val gson = Gson()

    @Test
    fun `extract succeeds for valid meta, log, and voice entries`() {
        val voiceBytes = byteArrayOf(10, 20, 30, 40)
        val zipBytes = buildZip(
            WearTicketSubmitMeta.META_ENTRY to VALID_META_JSON.toByteArray(Charsets.UTF_8),
            WearTicketSubmitMeta.LOG_ENTRY to "watch log line".toByteArray(Charsets.UTF_8),
            WearTicketSubmitMeta.DEFAULT_VOICE_ENTRY to voiceBytes
        )

        val result = WearTicketZipExtractor.extract(
            ByteArrayInputStream(zipBytes),
            tempFolder.newFolder("extract-ok"),
            gson
        )

        assertTrue(result is WearTicketZipExtractResult.Extracted)
        val extracted = result as WearTicketZipExtractResult.Extracted
        assertEquals("req-100", extracted.meta.requestId)
        assertEquals("watch log line", extracted.logFile.readText())
        assertArrayEquals(voiceBytes, extracted.voiceFile.readBytes())
    }

    @Test
    fun `extract rejects path traversal entries`() {
        val zipBytes = buildZip(
            "../evil.txt" to "bad".toByteArray(Charsets.UTF_8),
            WearTicketSubmitMeta.META_ENTRY to VALID_META_JSON.toByteArray(Charsets.UTF_8),
            WearTicketSubmitMeta.LOG_ENTRY to "log".toByteArray(Charsets.UTF_8),
            WearTicketSubmitMeta.DEFAULT_VOICE_ENTRY to byteArrayOf(1, 2)
        )

        val result = WearTicketZipExtractor.extract(
            ByteArrayInputStream(zipBytes),
            tempFolder.newFolder("extract-traversal"),
            gson
        )

        assertEquals(
            WearTicketZipExtractResult.Invalid(WearTicketZipExtractor.REASON_MALFORMED),
            result
        )
    }

    @Test
    fun `extract rejects empty voice file`() {
        val zipBytes = buildZip(
            WearTicketSubmitMeta.META_ENTRY to VALID_META_JSON.toByteArray(Charsets.UTF_8),
            WearTicketSubmitMeta.LOG_ENTRY to "log".toByteArray(Charsets.UTF_8),
            WearTicketSubmitMeta.DEFAULT_VOICE_ENTRY to ByteArray(0)
        )

        val result = WearTicketZipExtractor.extract(
            ByteArrayInputStream(zipBytes),
            tempFolder.newFolder("extract-empty-voice"),
            gson
        )

        assertEquals(
            WearTicketZipExtractResult.Invalid(WearTicketZipExtractor.REASON_MISSING_VOICE),
            result
        )
    }

    @Test
    fun `extract rejects unsupported format version`() {
        val badMeta = """{"requestId":"req-100","formatVersion":99}"""
        val zipBytes = buildZip(
            WearTicketSubmitMeta.META_ENTRY to badMeta.toByteArray(Charsets.UTF_8),
            WearTicketSubmitMeta.LOG_ENTRY to "log".toByteArray(Charsets.UTF_8),
            WearTicketSubmitMeta.DEFAULT_VOICE_ENTRY to byteArrayOf(1)
        )

        val result = WearTicketZipExtractor.extract(
            ByteArrayInputStream(zipBytes),
            tempFolder.newFolder("extract-bad-ver"),
            gson
        )

        assertEquals(
            WearTicketZipExtractResult.Invalid(WearTicketZipExtractor.REASON_UNSUPPORTED),
            result
        )
    }

    @Test
    fun `extract rejects oversized meta json`() {
        val oversized = ByteArray(WearTicketZipExtractor.MAX_META_BYTES.toInt() + 1) { 'a'.code.toByte() }
        val zipBytes = buildZip(
            WearTicketSubmitMeta.META_ENTRY to oversized,
            WearTicketSubmitMeta.LOG_ENTRY to "log".toByteArray(Charsets.UTF_8),
            WearTicketSubmitMeta.DEFAULT_VOICE_ENTRY to byteArrayOf(1)
        )

        val result = WearTicketZipExtractor.extract(
            ByteArrayInputStream(zipBytes),
            tempFolder.newFolder("extract-oversized-meta"),
            gson
        )

        assertEquals(
            WearTicketZipExtractResult.Invalid(WearTicketZipExtractor.REASON_TOO_LARGE),
            result
        )
    }

    private fun buildZip(vararg entries: Pair<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            entries.forEach { (name, data) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(data)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private companion object {
        const val VALID_META_JSON =
            "{\"requestId\":\"req-100\",\"formatVersion\":1,\"appVersionName\":\"2.60\"," +
                "\"appVersionCode\":260,\"deviceModel\":\"Watch\",\"androidRelease\":\"14\"," +
                "\"capturedAtEpochMillis\":1700000000000,\"voiceDurationMillis\":5000}"
    }
}
