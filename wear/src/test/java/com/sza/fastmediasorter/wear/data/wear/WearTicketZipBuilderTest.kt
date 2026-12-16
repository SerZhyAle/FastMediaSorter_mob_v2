package com.sza.fastmediasorter.wear.data.wear

import com.google.gson.Gson
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream

class WearTicketZipBuilderTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val gson = Gson()

    @Test
    fun `writeBundle packs meta, watch log, and voice bytes`() {
        val voiceBytes = byteArrayOf(1, 2, 3, 4, 5, 6)
        val voiceFile = tempFolder.newFile("voice.m4a").apply { writeBytes(voiceBytes) }
        val meta = WearTicketSubmitMeta(
            requestId = "req-1",
            appVersionName = "2.60.1",
            appVersionCode = 260L,
            deviceModel = "Pixel Watch",
            androidRelease = "14",
            capturedAtEpochMillis = 1_700_000_000_000L,
            voiceDurationMillis = 4_200L
        )
        val out = ByteArrayOutputStream()

        WearTicketZipBuilder.writeBundle(out, meta, "line-1\nline-2", voiceFile, gson)

        val entries = unzipEntries(out.toByteArray())
        assertEquals(
            setOf(
                WearTicketSubmitMeta.META_ENTRY,
                WearTicketSubmitMeta.LOG_ENTRY,
                WearTicketSubmitMeta.DEFAULT_VOICE_ENTRY
            ),
            entries.keys
        )
        val decodedMeta = gson.fromJson(
            entries.getValue(WearTicketSubmitMeta.META_ENTRY).toString(Charsets.UTF_8),
            WearTicketSubmitMeta::class.java
        )
        assertEquals("req-1", decodedMeta.requestId)
        assertEquals(WearTicketSubmitMeta.FORMAT_VERSION, decodedMeta.formatVersion)
        assertEquals(4_200L, decodedMeta.voiceDurationMillis)

        val logText = entries.getValue(WearTicketSubmitMeta.LOG_ENTRY).toString(Charsets.UTF_8)
        assertTrue(logText.contains("Pixel Watch"))
        assertTrue(logText.contains("line-1\nline-2"))
        assertArrayEquals(voiceBytes, entries.getValue(WearTicketSubmitMeta.DEFAULT_VOICE_ENTRY))
    }

    @Test
    fun `writeBundle uses non-empty fallback when log buffer is empty`() {
        val voiceFile = tempFolder.newFile("voice.m4a").apply { writeBytes(byteArrayOf(7, 8)) }
        val meta = WearTicketSubmitMeta(requestId = "req-2", capturedAtEpochMillis = 1_700_000_000_000L)
        val out = ByteArrayOutputStream()

        WearTicketZipBuilder.writeBundle(out, meta, "", voiceFile, gson)

        val entries = unzipEntries(out.toByteArray())
        val logText = entries.getValue(WearTicketSubmitMeta.LOG_ENTRY).toString(Charsets.UTF_8)
        assertTrue(logText.contains("(log buffer empty)"))
    }

    private fun unzipEntries(bytes: ByteArray): Map<String, ByteArray> {
        val map = linkedMapOf<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                map[entry.name] = zip.readBytes()
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
        return map
    }
}
