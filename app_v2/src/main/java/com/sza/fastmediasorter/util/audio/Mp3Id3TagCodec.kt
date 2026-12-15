package com.sza.fastmediasorter.util.audio

import com.sza.fastmediasorter.domain.model.AudioTagEditSpec
import com.sza.fastmediasorter.domain.model.AudioTagValues
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.charset.Charset

/**
 * Lossless ID3v2.3/v2.4 tag reader and writer for MP3 files.
 * Updates TIT2/TPE1/TALB (and any existing trailing ID3v1 block) while preserving all other ID3v2
 * frames such as APIC cover art and streaming MP3 audio frames byte-for-byte.
 */
object Mp3Id3TagCodec {

    private const val ID3_HEADER_SIZE = 10
    private const val ID3_SIZE_OFFSET = 6
    private const val ID3_VERSION_OFFSET = 3
    private const val ID3_FLAGS_OFFSET = 5
    private const val FRAME_HEADER_SIZE = 10
    private const val FRAME_ID_SIZE = 4
    private const val FRAME_SIZE_OFFSET = 4
    private const val FRAME_FLAGS_OFFSET = 8
    private const val ID3_EXT_HEADER_FLAG = 0x40
    private const val ID3_UNSYNC_FLAG = 0x80
    private const val ID3_VERSION_3 = 3
    private const val ID3_VERSION_4 = 4
    private const val TEXT_ENCODING_ISO_8859_1 = 0x00
    private const val TEXT_ENCODING_UTF16_BOM = 0x01
    private const val TEXT_ENCODING_UTF16_BE = 0x02
    private const val TEXT_ENCODING_UTF8 = 0x03
    private const val UTF16_BOM_SIZE = 2
    private const val UTF16_PAYLOAD_HEADER_SIZE = 3
    private const val BOM_LE_FIRST = 0xFF
    private const val BOM_LE_SECOND = 0xFE
    private const val ID3V1_TAG_SIZE = 128
    private const val ID3V1_FIELD_LEN = 30
    private const val ID3V1_TITLE_OFFSET = 3
    private const val ID3V1_ARTIST_OFFSET = 33
    private const val ID3V1_ALBUM_OFFSET = 63
    private const val SYNC_BYTE_MASK = 0x7F
    private const val SYNC_SHIFT_1 = 7
    private const val SYNC_SHIFT_2 = 14
    private const val SYNC_SHIFT_3 = 21
    private const val BYTE_MASK = 0xFF
    private const val COPY_BUFFER_SIZE = 16384

    private const val FRAME_TITLE = "TIT2"
    private const val FRAME_ARTIST = "TPE1"
    private const val FRAME_ALBUM = "TALB"
    private val MANAGED_FRAMES = setOf(FRAME_TITLE, FRAME_ARTIST, FRAME_ALBUM)

    private data class ParsedId3v2(
        val totalTagBytes: Int,
        val majorVersion: Int,
        val flags: Int,
        val frames: List<RawFrame>,
    )

    private data class RawFrame(
        val id: String,
        val flags: ByteArray,
        val payload: ByteArray,
    )

    fun read(file: File): AudioTagValues {
        val parsed = parseId3v2(file)
        var title: String? = null
        var artist: String? = null
        var album: String? = null
        if (parsed != null) {
            for (frame in parsed.frames) {
                when (frame.id) {
                    FRAME_TITLE -> title = decodeTextFrame(frame.payload)
                    FRAME_ARTIST -> artist = decodeTextFrame(frame.payload)
                    FRAME_ALBUM -> album = decodeTextFrame(frame.payload)
                }
            }
        }
        return if (title != null || artist != null || album != null) {
            AudioTagValues(artist = artist, title = title, album = album, isWritableFormat = true)
        } else {
            readTrailingId3v1(file) ?: AudioTagValues(isWritableFormat = true)
        }
    }

    fun write(sourceFile: File, output: OutputStream, spec: AudioTagEditSpec) {
        val current = read(sourceFile)
        val parsed = parseId3v2(sourceFile)
        val newTitle = if (spec.updateTitle) spec.title?.trim()?.ifEmpty { null } else current.title
        val newArtist = if (spec.updateArtist) spec.artist?.trim()?.ifEmpty { null } else current.artist
        val newAlbum = if (spec.updateAlbum) spec.album?.trim()?.ifEmpty { null } else current.album

        val preservedFrames = parsed?.frames?.filterNot { it.id in MANAGED_FRAMES }.orEmpty()
        val rebuiltFrames = ArrayList<RawFrame>(preservedFrames.size + MANAGED_FRAMES.size)
        rebuiltFrames.addAll(preservedFrames)
        newTitle?.let { rebuiltFrames.add(encodeTextFrame(FRAME_TITLE, it)) }
        newArtist?.let { rebuiltFrames.add(encodeTextFrame(FRAME_ARTIST, it)) }
        newAlbum?.let { rebuiltFrames.add(encodeTextFrame(FRAME_ALBUM, it)) }

        val frameStream = ByteArrayOutputStream()
        for (frame in rebuiltFrames) {
            frameStream.write(frame.id.toByteArray(Charsets.ISO_8859_1))
            frameStream.write(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(frame.payload.size).array())
            frameStream.write(frame.flags)
            frameStream.write(frame.payload)
        }
        val bodyBytes = frameStream.toByteArray()
        val tagHeader = ByteArray(ID3_HEADER_SIZE)
        tagHeader[0] = 'I'.code.toByte()
        tagHeader[1] = 'D'.code.toByte()
        tagHeader[2] = '3'.code.toByte()
        tagHeader[ID3_VERSION_OFFSET] = ID3_VERSION_3.toByte()
        tagHeader[ID3_VERSION_OFFSET + 1] = 0
        tagHeader[ID3_FLAGS_OFFSET] = 0
        writeSyncSafeInt(tagHeader, ID3_SIZE_OFFSET, bodyBytes.size)

        output.write(tagHeader)
        output.write(bodyBytes)

        val audioStart = parsed?.totalTagBytes?.toLong() ?: 0L
        val trailingId3v1 = readTrailingId3v1Bytes(sourceFile, audioStart)
        val audioEnd = sourceFile.length() - if (trailingId3v1 != null) ID3V1_TAG_SIZE else 0
        if (audioEnd < audioStart) throw IOException("Corrupt MP3 tag bounds in ${sourceFile.name}")

        copyRange(sourceFile, audioStart, audioEnd - audioStart, output)

        if (trailingId3v1 != null) {
            writeUpdatedId3v1Field(trailingId3v1, ID3V1_TITLE_OFFSET, newTitle)
            writeUpdatedId3v1Field(trailingId3v1, ID3V1_ARTIST_OFFSET, newArtist)
            writeUpdatedId3v1Field(trailingId3v1, ID3V1_ALBUM_OFFSET, newAlbum)
            output.write(trailingId3v1)
        }
    }

    private fun parseId3v2(file: File): ParsedId3v2? {
        if (!file.exists() || file.length() < ID3_HEADER_SIZE) return null
        val header = ByteArray(ID3_HEADER_SIZE)
        var parsed: ParsedId3v2? = null
        FileInputStream(file).use { input ->
            if (input.read(header) == ID3_HEADER_SIZE && isSupportedId3Header(header)) {
                val major = header[ID3_VERSION_OFFSET].toInt() and BYTE_MASK
                val flags = header[ID3_FLAGS_OFFSET].toInt() and BYTE_MASK
                val tagBodySize = readSyncSafeInt(header, ID3_SIZE_OFFSET)
                val validSize = tagBodySize >= 0 && ID3_HEADER_SIZE.toLong() + tagBodySize <= file.length()
                if (validSize && (flags and ID3_UNSYNC_FLAG) == 0) {
                    val body = readExactly(input, tagBodySize)
                    if (body != null) {
                        parsed = ParsedId3v2(
                            totalTagBytes = ID3_HEADER_SIZE + tagBodySize,
                            majorVersion = major,
                            flags = flags,
                            frames = parseFrames(body, major, flags),
                        )
                    }
                }
            }
        }
        return parsed
    }

    private fun isSupportedId3Header(header: ByteArray): Boolean {
        val magicOk = header[0] == 'I'.code.toByte() &&
            header[1] == 'D'.code.toByte() &&
            header[2] == '3'.code.toByte()
        val major = header[ID3_VERSION_OFFSET].toInt() and BYTE_MASK
        return magicOk && (major == ID3_VERSION_3 || major == ID3_VERSION_4)
    }

    private fun readExactly(input: FileInputStream, length: Int): ByteArray? {
        val body = ByteArray(length)
        var offset = 0
        var eof = false
        while (!eof && offset < length) {
            val read = input.read(body, offset, length - offset)
            if (read <= 0) eof = true else offset += read
        }
        return if (offset == length) body else null
    }

    private fun parseFrames(body: ByteArray, majorVersion: Int, flags: Int): List<RawFrame> {
        var pos = 0
        if ((flags and ID3_EXT_HEADER_FLAG) != 0 && body.size >= Int.SIZE_BYTES) {
            val extSize = if (majorVersion == ID3_VERSION_4) {
                readSyncSafeInt(body, 0)
            } else {
                ByteBuffer.wrap(body, 0, Int.SIZE_BYTES).int + Int.SIZE_BYTES
            }
            if (extSize in 1..body.size) pos = extSize
        }
        val frames = mutableListOf<RawFrame>()
        var stop = false
        while (!stop && pos + FRAME_HEADER_SIZE <= body.size) {
            val id = String(body, pos, FRAME_ID_SIZE, Charsets.ISO_8859_1)
            val validId = body[pos] != 0.toByte() && id.all { it in 'A'..'Z' || it in '0'..'9' }
            val size = if (majorVersion == ID3_VERSION_4) {
                readSyncSafeInt(body, pos + FRAME_SIZE_OFFSET)
            } else {
                ByteBuffer.wrap(body, pos + FRAME_SIZE_OFFSET, Int.SIZE_BYTES).int
            }
            if (!validId || size < 0 || pos + FRAME_HEADER_SIZE + size > body.size) {
                stop = true
            } else {
                val frameFlags = body.copyOfRange(pos + FRAME_FLAGS_OFFSET, pos + FRAME_HEADER_SIZE)
                val payload = body.copyOfRange(pos + FRAME_HEADER_SIZE, pos + FRAME_HEADER_SIZE + size)
                frames.add(RawFrame(id, frameFlags, payload))
                pos += FRAME_HEADER_SIZE + size
            }
        }
        return frames
    }

    private fun encodeTextFrame(id: String, value: String): RawFrame {
        val textBytes = value.toByteArray(Charsets.UTF_16LE)
        val payload = ByteArray(UTF16_PAYLOAD_HEADER_SIZE + textBytes.size)
        payload[0] = TEXT_ENCODING_UTF16_BOM.toByte()
        payload[1] = BOM_LE_FIRST.toByte()
        payload[2] = BOM_LE_SECOND.toByte()
        System.arraycopy(textBytes, 0, payload, UTF16_PAYLOAD_HEADER_SIZE, textBytes.size)
        return RawFrame(id, byteArrayOf(0, 0), payload)
    }

    private fun decodeTextFrame(payload: ByteArray): String? {
        if (payload.isEmpty()) return null
        val raw = when (payload[0].toInt() and BYTE_MASK) {
            TEXT_ENCODING_ISO_8859_1 -> String(payload, 1, payload.size - 1, Charsets.ISO_8859_1)
            TEXT_ENCODING_UTF16_BOM -> decodeUtf16WithBom(payload, 1)
            TEXT_ENCODING_UTF16_BE -> String(payload, 1, payload.size - 1, Charsets.UTF_16BE)
            TEXT_ENCODING_UTF8 -> String(payload, 1, payload.size - 1, Charsets.UTF_8)
            else -> String(payload, 1, payload.size - 1, Charsets.UTF_8)
        }
        return raw.trimEnd('\u0000').trim().ifEmpty { null }
    }

    private fun decodeUtf16WithBom(payload: ByteArray, start: Int): String {
        if (payload.size - start < UTF16_BOM_SIZE) return ""
        val b0 = payload[start].toInt() and BYTE_MASK
        val b1 = payload[start + 1].toInt() and BYTE_MASK
        val charset: Charset? = when {
            b0 == BOM_LE_FIRST && b1 == BOM_LE_SECOND -> Charsets.UTF_16LE
            b0 == BOM_LE_SECOND && b1 == BOM_LE_FIRST -> Charsets.UTF_16BE
            else -> null
        }
        return if (charset == null) {
            String(payload, start, payload.size - start, Charsets.UTF_16)
        } else {
            String(payload, start + UTF16_BOM_SIZE, payload.size - start - UTF16_BOM_SIZE, charset)
        }
    }

    private fun readTrailingId3v1(file: File): AudioTagValues? {
        val block = readTrailingId3v1Bytes(file, 0L) ?: return null
        return AudioTagValues(
            title = readFixedAscii(block, ID3V1_TITLE_OFFSET),
            artist = readFixedAscii(block, ID3V1_ARTIST_OFFSET),
            album = readFixedAscii(block, ID3V1_ALBUM_OFFSET),
            isWritableFormat = true,
        )
    }

    private fun readTrailingId3v1Bytes(file: File, minOffset: Long): ByteArray? {
        if (file.length() - minOffset < ID3V1_TAG_SIZE) return null
        val tail = ByteArray(ID3V1_TAG_SIZE)
        val bytesRead = FileInputStream(file).use { input ->
            val skip = file.length() - ID3V1_TAG_SIZE
            var skipped = 0L
            while (skipped < skip) {
                val n = input.skip(skip - skipped)
                if (n <= 0) break
                skipped += n
            }
            input.read(tail)
        }
        val hasTag = bytesRead == ID3V1_TAG_SIZE &&
            tail[0] == 'T'.code.toByte() &&
            tail[1] == 'A'.code.toByte() &&
            tail[2] == 'G'.code.toByte()
        return if (hasTag) tail else null
    }

    private fun readFixedAscii(block: ByteArray, offset: Int): String? =
        String(block, offset, ID3V1_FIELD_LEN, Charsets.ISO_8859_1)
            .trimEnd('\u0000', ' ')
            .ifEmpty { null }

    private fun writeUpdatedId3v1Field(block: ByteArray, offset: Int, value: String?) {
        block.fill(0, offset, offset + ID3V1_FIELD_LEN)
        if (value == null) return
        val bytes = value.toByteArray(Charsets.ISO_8859_1)
        val count = minOf(bytes.size, ID3V1_FIELD_LEN)
        System.arraycopy(bytes, 0, block, offset, count)
    }

    private fun copyRange(sourceFile: File, offset: Long, length: Long, output: OutputStream) {
        FileInputStream(sourceFile).use { input ->
            var skipped = 0L
            while (skipped < offset) {
                val n = input.skip(offset - skipped)
                if (n <= 0) break
                skipped += n
            }
            val buffer = ByteArray(COPY_BUFFER_SIZE)
            var remaining = length
            while (remaining > 0L) {
                val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                val read = input.read(buffer, 0, toRead)
                if (read <= 0) break
                output.write(buffer, 0, read)
                remaining -= read
            }
        }
    }

    private fun readSyncSafeInt(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and SYNC_BYTE_MASK) shl SYNC_SHIFT_3) or
            ((bytes[offset + 1].toInt() and SYNC_BYTE_MASK) shl SYNC_SHIFT_2) or
            ((bytes[offset + 2].toInt() and SYNC_BYTE_MASK) shl SYNC_SHIFT_1) or
            (bytes[offset + ID3_VERSION_OFFSET].toInt() and SYNC_BYTE_MASK)

    private fun writeSyncSafeInt(target: ByteArray, offset: Int, value: Int) {
        target[offset] = ((value ushr SYNC_SHIFT_3) and SYNC_BYTE_MASK).toByte()
        target[offset + 1] = ((value ushr SYNC_SHIFT_2) and SYNC_BYTE_MASK).toByte()
        target[offset + 2] = ((value ushr SYNC_SHIFT_1) and SYNC_BYTE_MASK).toByte()
        target[offset + ID3_VERSION_OFFSET] = (value and SYNC_BYTE_MASK).toByte()
    }
}
