package com.sza.fastmediasorter.util.audio

import com.sza.fastmediasorter.domain.model.AudioTagEditSpec
import com.sza.fastmediasorter.domain.model.AudioTagValues
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Lossless VorbisComment reader and writer for FLAC files.
 * Preserves STREAMINFO, PICTURE, SEEKTABLE, non-target comments, and audio frames byte-for-byte.
 */
object FlacVorbisTagCodec {

    private const val MAGIC = "fLaC"
    private const val MAGIC_SIZE = 4
    private const val BLOCK_HEADER_SIZE = 4
    private const val LAST_BLOCK_MASK = 0x80
    private const val BLOCK_TYPE_MASK = 0x7F
    private const val BLOCK_TYPE_VORBIS_COMMENT = 4
    private const val BYTE_MASK = 0xFF
    private const val SHIFT_HIGH_BYTE = 16
    private const val SHIFT_MID_BYTE = 8
    private const val LENGTH_BYTE_3_INDEX = 3
    private const val COPY_BUFFER_SIZE = 16384
    private const val DEFAULT_VENDOR = "FastMediaSorter"

    private const val KEY_TITLE = "TITLE"
    private const val KEY_ARTIST = "ARTIST"
    private const val KEY_ALBUM = "ALBUM"
    private val MANAGED_KEYS = setOf(KEY_TITLE, KEY_ARTIST, KEY_ALBUM)

    private data class MetadataBlock(
        val type: Int,
        val data: ByteArray,
    )

    private data class VorbisComments(
        val vendor: String,
        val entries: List<Pair<String, String>>,
    )

    fun read(file: File): AudioTagValues {
        val (blocks, _) = parseBlocks(file)
        val commentBlock = blocks.firstOrNull { it.type == BLOCK_TYPE_VORBIS_COMMENT }
            ?: return AudioTagValues(isWritableFormat = true)
        val comments = parseVorbisComment(commentBlock.data)
        var title: String? = null
        var artist: String? = null
        var album: String? = null
        for ((key, value) in comments.entries) {
            when (key.uppercase()) {
                KEY_TITLE -> title = title ?: value.ifBlank { null }
                KEY_ARTIST -> artist = artist ?: value.ifBlank { null }
                KEY_ALBUM -> album = album ?: value.ifBlank { null }
            }
        }
        return AudioTagValues(artist = artist, title = title, album = album, isWritableFormat = true)
    }

    fun write(sourceFile: File, output: OutputStream, spec: AudioTagEditSpec) {
        val (blocks, audioOffset) = parseBlocks(sourceFile)
        val current = read(sourceFile)
        val newTitle = if (spec.updateTitle) spec.title?.trim()?.ifEmpty { null } else current.title
        val newArtist = if (spec.updateArtist) spec.artist?.trim()?.ifEmpty { null } else current.artist
        val newAlbum = if (spec.updateAlbum) spec.album?.trim()?.ifEmpty { null } else current.album

        val existingComment = blocks.firstOrNull { it.type == BLOCK_TYPE_VORBIS_COMMENT }
            ?.let { parseVorbisComment(it.data) }
        val vendor = existingComment?.vendor ?: DEFAULT_VENDOR
        val preserved = existingComment?.entries
            ?.filterNot { it.first.uppercase() in MANAGED_KEYS }
            .orEmpty()
        val merged = buildList {
            addAll(preserved)
            newArtist?.let { add(KEY_ARTIST to it) }
            newTitle?.let { add(KEY_TITLE to it) }
            newAlbum?.let { add(KEY_ALBUM to it) }
        }
        val encodedComment = encodeVorbisComment(vendor, merged)
        val outBlocks = blocks.filterNot { it.type == BLOCK_TYPE_VORBIS_COMMENT } +
            MetadataBlock(BLOCK_TYPE_VORBIS_COMMENT, encodedComment)

        output.write(MAGIC.toByteArray(Charsets.ISO_8859_1))
        outBlocks.forEachIndexed { index, block ->
            val isLast = index == outBlocks.lastIndex
            val headerByte = (block.type and BLOCK_TYPE_MASK) or if (isLast) LAST_BLOCK_MASK else 0
            output.write(headerByte)
            output.write((block.data.size ushr SHIFT_HIGH_BYTE) and BYTE_MASK)
            output.write((block.data.size ushr SHIFT_MID_BYTE) and BYTE_MASK)
            output.write(block.data.size and BYTE_MASK)
            output.write(block.data)
        }

        FileInputStream(sourceFile).use { input ->
            var skipped = 0L
            while (skipped < audioOffset) {
                val n = input.skip(audioOffset - skipped)
                if (n <= 0) break
                skipped += n
            }
            val buffer = ByteArray(COPY_BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                output.write(buffer, 0, read)
            }
        }
    }

    private fun parseBlocks(file: File): Pair<List<MetadataBlock>, Long> {
        if (!file.exists() || file.length() < MAGIC_SIZE + BLOCK_HEADER_SIZE) {
            throw IOException("Not a valid FLAC file: ${file.name}")
        }
        return FileInputStream(file).use { input ->
            val magic = ByteArray(MAGIC_SIZE)
            val magicOk = input.read(magic) == MAGIC_SIZE && String(magic, Charsets.ISO_8859_1) == MAGIC
            require(magicOk) { "Missing fLaC header in ${file.name}" }
            val blocks = mutableListOf<MetadataBlock>()
            var offset = MAGIC_SIZE.toLong()
            var isLast = false
            while (!isLast) {
                val header = ByteArray(BLOCK_HEADER_SIZE)
                if (input.read(header) < BLOCK_HEADER_SIZE) {
                    throw IOException("Truncated FLAC metadata header in ${file.name}")
                }
                val first = header[0].toInt() and BYTE_MASK
                isLast = (first and LAST_BLOCK_MASK) != 0
                val type = first and BLOCK_TYPE_MASK
                val length = ((header[1].toInt() and BYTE_MASK) shl SHIFT_HIGH_BYTE) or
                    ((header[2].toInt() and BYTE_MASK) shl SHIFT_MID_BYTE) or
                    (header[LENGTH_BYTE_3_INDEX].toInt() and BYTE_MASK)
                val data = readBlockData(input, length, file.name)
                blocks.add(MetadataBlock(type, data))
                offset += BLOCK_HEADER_SIZE + length
            }
            blocks to offset
        }
    }

    private fun readBlockData(input: FileInputStream, length: Int, fileName: String): ByteArray {
        val data = ByteArray(length)
        var readTotal = 0
        while (readTotal < length) {
            val n = input.read(data, readTotal, length - readTotal)
            if (n <= 0) throw IOException("Truncated FLAC metadata block in $fileName")
            readTotal += n
        }
        return data
    }

    private fun parseVorbisComment(data: ByteArray): VorbisComments {
        val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        val vendorLen = if (buf.remaining() >= Int.SIZE_BYTES) buf.int.coerceIn(0, buf.remaining()) else 0
        val vendorBytes = ByteArray(vendorLen)
        if (vendorLen > 0) buf.get(vendorBytes)
        val vendor = String(vendorBytes, Charsets.UTF_8)
        val entries = mutableListOf<Pair<String, String>>()
        if (buf.remaining() >= Int.SIZE_BYTES) {
            val count = buf.int.coerceAtLeast(0)
            var idx = 0
            var stop = false
            while (!stop && idx < count && buf.remaining() >= Int.SIZE_BYTES) {
                val len = buf.int
                if (len < 0 || len > buf.remaining()) {
                    stop = true
                } else {
                    val itemBytes = ByteArray(len)
                    buf.get(itemBytes)
                    val text = String(itemBytes, Charsets.UTF_8)
                    val eqIdx = text.indexOf('=')
                    if (eqIdx > 0) {
                        entries.add(text.substring(0, eqIdx) to text.substring(eqIdx + 1))
                    }
                    idx++
                }
            }
        }
        return VorbisComments(vendor, entries)
    }

    private fun encodeVorbisComment(vendor: String, entries: List<Pair<String, String>>): ByteArray {
        val out = ByteArrayOutputStream()
        val vendorBytes = vendor.toByteArray(Charsets.UTF_8)
        out.write(littleEndianInt(vendorBytes.size))
        out.write(vendorBytes)
        out.write(littleEndianInt(entries.size))
        for ((key, value) in entries) {
            val itemBytes = "$key=$value".toByteArray(Charsets.UTF_8)
            out.write(littleEndianInt(itemBytes.size))
            out.write(itemBytes)
        }
        return out.toByteArray()
    }

    private fun littleEndianInt(value: Int): ByteArray =
        ByteBuffer.allocate(Int.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array()
}
