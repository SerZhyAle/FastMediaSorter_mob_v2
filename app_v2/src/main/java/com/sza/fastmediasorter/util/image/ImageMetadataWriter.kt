package com.sza.fastmediasorter.util.image

import com.sza.fastmediasorter.util.InPlaceFileReplacer
import com.sza.fastmediasorter.util.PngTimeChunk
import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32

/**
 * Splices [ImageMetadata] into an image `Bitmap.compress` has just encoded. The container is taken from
 * the encoded bytes, never from a file name.
 */
object ImageMetadataWriter {

    private const val JPEG_MARKER_PREFIX = 0xFF.toByte()
    private const val JPEG_APP1 = 0xFFE1
    private const val JPEG_APP13 = 0xFFED
    private const val JPEG_LENGTH_SIZE = 2
    private const val MAX_SEGMENT_PAYLOAD = 0xFFFF - JPEG_LENGTH_SIZE

    private const val PNG_HEAD_SIZE = 33
    private const val PNG_LENGTH_AND_CRC_SIZE = 8

    private const val WEBP_HEAD_SIZE = 12
    private const val RIFF_SIZE_OFFSET = 4
    private const val CHUNK_HEADER_SIZE = 8
    private const val VP8X_PAYLOAD_SIZE = 10
    private const val VP8X_XMP_FLAG = 0x04
    private const val VP8X_EXIF_FLAG = 0x08
    private const val VP8X_ALPHA_FLAG = 0x10
    private const val VP8X_WIDTH_OFFSET = 4
    private const val VP8X_HEIGHT_OFFSET = 7
    private const val VP8L_PROBE_SIZE = 5
    private const val VP8L_ALPHA_BYTE = 4
    private const val VP8L_ALPHA_BIT = 0x10
    private const val BITS_PER_BYTE = 8
    private const val UINT24_SIZE = 3

    /** Rewrites [file], an encoded image of [width] x [height], with [metadata] inside. */
    fun embedInto(file: File, metadata: ImageMetadata, width: Int, height: Int) {
        if (metadata.isEmpty) return
        InPlaceFileReplacer.replace(file, "meta") { out ->
            file.inputStream().buffered().use { embed(it, out, metadata, width, height) }
            true
        }
    }

    /** [encoded] with [metadata] inside. */
    fun embed(encoded: ByteArray, metadata: ImageMetadata, width: Int, height: Int): ByteArray {
        if (metadata.isEmpty) return encoded
        val output = ByteArrayOutputStream(encoded.size)
        embed(encoded.inputStream(), output, metadata, width, height)
        return output.toByteArray()
    }

    /** Copies [encoded] to [output], adding [metadata] corrected for its [width] x [height] upright pixels. */
    fun embed(encoded: InputStream, output: OutputStream, metadata: ImageMetadata, width: Int, height: Int) {
        val corrected = metadata.forUprightPixels(width, height)
        val input = DataInputStream(encoded)
        val start = ByteArray(2).also(input::readFully)
        when {
            start[0] == JPEG_MARKER_PREFIX -> embedInJpeg(start, input, output, corrected)
            !start.startsWithAscii("RI") -> embedInPng(start, input, output, corrected)
            // Only EXIF and XMP have a WebP carrier; without them the file keeps its plain header.
            corrected.exif == null && corrected.xmp == null -> {
                output.write(start)
                input.copyTo(output)
            }
            else -> embedInWebp(start, input, output, corrected, width to height)
        }
    }

    private fun embedInJpeg(start: ByteArray, input: InputStream, output: OutputStream, metadata: ImageMetadata) {
        output.write(start)
        metadata.exif?.let { writeSegment(output, JPEG_APP1, ImageMetadata.EXIF_PREFIX.toLatin1() + it) }
        metadata.xmp?.let { writeSegment(output, JPEG_APP1, XMP_JPEG_PREFIX.toLatin1() + it) }
        metadata.iptc?.let { writeSegment(output, JPEG_APP13, PhotoshopResources.writeIptc(it)) }
        input.copyTo(output)
    }

    private fun writeSegment(output: OutputStream, marker: Int, payload: ByteArray) {
        if (payload.size > MAX_SEGMENT_PAYLOAD) {
            Timber.w("Metadata block of %d bytes does not fit a JPEG segment, skipped", payload.size)
            return
        }
        val header = ByteBuffer.allocate(Short.SIZE_BYTES + JPEG_LENGTH_SIZE)
            .putShort(marker.toShort())
            .putShort((payload.size + JPEG_LENGTH_SIZE).toShort())
        output.write(header.array())
        output.write(payload)
    }

    // The encoder always opens with the signature and IHDR, so metadata goes after a fixed-size head.
    // tIME comes first: CAPTURE-OUTPUT rule 16 places it right after IHDR.
    private fun embedInPng(start: ByteArray, input: DataInputStream, output: OutputStream, metadata: ImageMetadata) {
        output.write(start)
        output.write(ByteArray(PNG_HEAD_SIZE - start.size).also(input::readFully))
        metadata.pngTime?.let { writePngChunk(output, PngTimeChunk.TYPE, it) }
        metadata.exif?.let { writePngChunk(output, "eXIf", it) }
        metadata.xmp?.let { writePngChunk(output, "iTXt", XMP_PNG_PREFIX.toLatin1() + it) }
        input.copyTo(output)
    }

    private fun writePngChunk(output: OutputStream, type: String, data: ByteArray) {
        val typed = type.toLatin1() + data
        val crc = CRC32().apply { update(typed) }
        val chunk = ByteBuffer.allocate(typed.size + PNG_LENGTH_AND_CRC_SIZE)
            .putInt(data.size)
            .put(typed)
            .putInt(crc.value.toInt())
        output.write(chunk.array())
    }

    /** WebP metadata needs the extended header, which a plain lossy or lossless file does not have. */
    private fun embedInWebp(
        start: ByteArray,
        input: DataInputStream,
        output: OutputStream,
        metadata: ImageMetadata,
        size: Pair<Int, Int>,
    ) {
        val head = littleEndian(start + ByteArray(WEBP_HEAD_SIZE - start.size).also(input::readFully))
        val chunkHeader = ByteArray(CHUNK_HEADER_SIZE).also(input::readFully)
        val extended = chunkHeader.startsWithAscii("VP8X")
        val payload = ByteArray(if (extended) VP8X_PAYLOAD_SIZE else VP8L_PROBE_SIZE).also(input::readFully)
        val vp8x = if (extended) payload else newVp8x(chunkHeader, payload, size)
        val exifFlag = if (metadata.exif != null) VP8X_EXIF_FLAG else 0
        val xmpFlag = if (metadata.xmp != null) VP8X_XMP_FLAG else 0
        vp8x[0] = (vp8x[0].toInt() or exifFlag or xmpFlag).toByte()

        val tail = ByteArrayOutputStream()
        metadata.exif?.let { writeRiffChunk(tail, "EXIF", it) }
        metadata.xmp?.let { writeRiffChunk(tail, "XMP ", it) }
        val added = tail.size() + if (extended) 0 else CHUNK_HEADER_SIZE + VP8X_PAYLOAD_SIZE
        head.putInt(RIFF_SIZE_OFFSET, head.getInt(RIFF_SIZE_OFFSET) + added)

        output.write(head.array())
        writeRiffChunk(output, "VP8X", vp8x)
        if (!extended) {
            output.write(chunkHeader)
            output.write(payload)
        }
        input.copyTo(output)
        tail.writeTo(output)
    }

    private fun newVp8x(chunkHeader: ByteArray, payload: ByteArray, size: Pair<Int, Int>): ByteArray {
        val vp8x = ByteArray(VP8X_PAYLOAD_SIZE)
        val hasAlpha = chunkHeader.startsWithAscii("VP8L") &&
            payload[VP8L_ALPHA_BYTE].toInt() and VP8L_ALPHA_BIT != 0
        if (hasAlpha) vp8x[0] = VP8X_ALPHA_FLAG.toByte()
        putUint24(vp8x, VP8X_WIDTH_OFFSET, size.first - 1)
        putUint24(vp8x, VP8X_HEIGHT_OFFSET, size.second - 1)
        return vp8x
    }

    private fun putUint24(target: ByteArray, offset: Int, value: Int) {
        repeat(UINT24_SIZE) { target[offset + it] = (value ushr (it * BITS_PER_BYTE)).toByte() }
    }

    private fun writeRiffChunk(output: OutputStream, type: String, data: ByteArray) {
        output.write(type.toLatin1())
        output.write(littleEndian(ByteArray(Int.SIZE_BYTES)).putInt(data.size).array())
        output.write(data)
        if (data.size % 2 != 0) output.write(0)
    }

    private fun littleEndian(bytes: ByteArray): ByteBuffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

    private fun String.toLatin1(): ByteArray = toByteArray(Charsets.ISO_8859_1)
}
