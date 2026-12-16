package com.sza.fastmediasorter.util.audio

import com.sza.fastmediasorter.domain.model.AudioTagEditSpec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer

class AudioTagEditorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `mp3 write updates TIT2 TPE1 TALB while preserving audio bytes and APIC`() {
        val mp3 = File(tempFolder.root, "track.mp3")
        val audioPayload = byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0x00, 0x11, 0x22, 0x33, 0x44)
        val apicPayload = byteArrayOf(0x00, 0x69, 0x6D, 0x61, 0x67, 0x65, 0x00, 0x03, 0x00, 0x55, 0x66)
        mp3.writeBytes(buildMp3WithId3v23(apicPayload, audioPayload))

        val spec = AudioTagEditSpec(
            artist = "Okean Elzy",
            title = "Bez Boyu",
            album = "Gloria",
            updateArtist = true,
            updateTitle = true,
            updateAlbum = true,
        )
        val result = AudioTagEditor.write(mp3, mp3, spec, File(tempFolder.root, "stage"))

        assertTrue(result.isSuccess)
        val readBack = AudioTagEditor.read(mp3)
        assertEquals("Okean Elzy", readBack.artist)
        assertEquals("Bez Boyu", readBack.title)
        assertEquals("Gloria", readBack.album)
        val bytes = mp3.readBytes()
        assertTrue(String(bytes, Charsets.ISO_8859_1).contains("APIC"))
        assertArrayEquals(audioPayload, bytes.copyOfRange(bytes.size - audioPayload.size, bytes.size))
    }

    @Test
    fun `flac write updates VorbisComment while keeping STREAMINFO and audio frames`() {
        val flac = File(tempFolder.root, "song.flac")
        val audioPayload = byteArrayOf(0xFF.toByte(), 0xF8.toByte(), 0x55, 0x66, 0x77, 0x88.toByte())
        flac.writeBytes(buildMinimalFlac(audioPayload))

        val spec = AudioTagEditSpec(
            artist = "Art",
            title = "Song Title",
            album = "Live Album",
            updateArtist = true,
            updateTitle = true,
            updateAlbum = true,
        )
        val result = AudioTagEditor.write(flac, flac, spec, File(tempFolder.root, "stage"))

        assertTrue(result.isSuccess)
        val readBack = AudioTagEditor.read(flac)
        assertEquals("Art", readBack.artist)
        assertEquals("Song Title", readBack.title)
        assertEquals("Live Album", readBack.album)
        val bytes = flac.readBytes()
        assertArrayEquals(audioPayload, bytes.copyOfRange(bytes.size - audioPayload.size, bytes.size))
    }

    @Test
    fun `mp4 write updates ilst atoms and shifts stco chunk offsets when moov precedes mdat`() {
        val m4a = File(tempFolder.root, "voice.m4a")
        val mdatPayload = byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05, 0x06)
        m4a.writeBytes(buildMinimalMp4MoovBeforeMdat(mdatPayload))

        val spec = AudioTagEditSpec(
            artist = "New Artist",
            title = "New Title",
            album = "New Album",
            updateArtist = true,
            updateTitle = true,
            updateAlbum = true,
        )
        val result = AudioTagEditor.write(m4a, m4a, spec, File(tempFolder.root, "stage"))

        assertTrue(result.isSuccess)
        val readBack = AudioTagEditor.read(m4a)
        assertEquals("New Artist", readBack.artist)
        assertEquals("New Title", readBack.title)
        assertEquals("New Album", readBack.album)

        val bytes = m4a.readBytes()
        val mdatIndex = indexOfAscii(bytes, "mdat") - 4
        val stcoIndex = indexOfAscii(bytes, "stco")
        val shiftedChunkOffset = ByteBuffer.wrap(bytes, stcoIndex + 12, 4).int
        assertEquals(mdatIndex + 8, shiftedChunkOffset)
    }

    @Test
    fun `unsupported wav format fails cleanly without modifying bytes`() {
        val wav = File(tempFolder.root, "clip.wav")
        val original = "RIFF\u0024\u0000\u0000\u0000WAVEfmt ".toByteArray(Charsets.ISO_8859_1)
        wav.writeBytes(original)

        val result = AudioTagEditor.write(
            wav,
            wav,
            AudioTagEditSpec(artist = "A", updateArtist = true),
            File(tempFolder.root, "stage"),
        )

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is UnsupportedAudioTagFormatException)
        assertArrayEquals(original, wav.readBytes())
    }

    private fun buildMp3WithId3v23(apicPayload: ByteArray, audioPayload: ByteArray): ByteArray {
        val frames = ByteArrayOutputStream()
        frames.write("APIC".toByteArray(Charsets.ISO_8859_1))
        frames.write(ByteBuffer.allocate(4).putInt(apicPayload.size).array())
        frames.write(byteArrayOf(0, 0))
        frames.write(apicPayload)
        val body = frames.toByteArray()
        val header = ByteArray(10)
        header[0] = 'I'.code.toByte()
        header[1] = 'D'.code.toByte()
        header[2] = '3'.code.toByte()
        header[3] = 3
        header[6] = ((body.size ushr 21) and 0x7F).toByte()
        header[7] = ((body.size ushr 14) and 0x7F).toByte()
        header[8] = ((body.size ushr 7) and 0x7F).toByte()
        header[9] = (body.size and 0x7F).toByte()
        return header + body + audioPayload
    }

    private fun buildMinimalFlac(audioPayload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("fLaC".toByteArray(Charsets.ISO_8859_1))
        out.write(0x80)
        out.write(0x00)
        out.write(0x00)
        out.write(34)
        out.write(ByteArray(34))
        out.write(audioPayload)
        return out.toByteArray()
    }

    private fun buildMinimalMp4MoovBeforeMdat(mdatPayload: ByteArray): ByteArray {
        val ftyp = wrapBox("ftyp", "M4A ".toByteArray(Charsets.ISO_8859_1) + ByteArray(4))
        val mdat = wrapBox("mdat", mdatPayload)

        val stcoPlaceholder = ByteArray(16)
        ByteBuffer.wrap(stcoPlaceholder).putInt(4, 1)
        val stco = wrapBox("stco", stcoPlaceholder)
        val stbl = wrapBox("stbl", stco)
        val minf = wrapBox("minf", stbl)
        val mdia = wrapBox("mdia", minf)
        val trak = wrapBox("trak", mdia)
        val moovBefore = wrapBox("moov", trak)

        val mdatStartOffset = ftyp.size + moovBefore.size
        val chunkOffset = mdatStartOffset + 8
        val stcoFixed = ByteArray(16)
        ByteBuffer.wrap(stcoFixed).putInt(4, 1).putInt(8, chunkOffset)
        val moovFixed = wrapBox(
            "moov",
            wrapBox("trak", wrapBox("mdia", wrapBox("minf", wrapBox("stbl", wrapBox("stco", stcoFixed))))),
        )
        return ftyp + moovFixed + mdat
    }

    private fun wrapBox(type: String, payload: ByteArray): ByteArray {
        val size = 8 + payload.size
        val out = ByteArray(size)
        ByteBuffer.wrap(out, 0, 4).putInt(size)
        System.arraycopy(type.toByteArray(Charsets.ISO_8859_1), 0, out, 4, 4)
        System.arraycopy(payload, 0, out, 8, payload.size)
        return out
    }

    private fun indexOfAscii(bytes: ByteArray, text: String): Int {
        val target = text.toByteArray(Charsets.ISO_8859_1)
        for (i in 0..bytes.size - target.size) {
            if (target.indices.all { bytes[i + it] == target[it] }) return i
        }
        return -1
    }
}
