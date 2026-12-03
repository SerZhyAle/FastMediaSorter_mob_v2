package com.sza.fastmediasorter.util.image

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import com.sza.fastmediasorter.util.PngTimeChunk
import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer

/** Reads the metadata an edited copy of a photo must keep. Unreadable metadata reads as none. */
object ImageMetadataReader {

    private const val SIGNATURE_SIZE = 12
    private const val UNSIGNED_SHORT_MASK = 0xFFFF
    private const val BITS_PER_BYTE = 8
    private const val MAX_BLOCK_SIZE = 16 * 1024 * 1024

    private const val JPEG_SOI = 0xFFD8
    private const val JPEG_APP1 = 0xFFE1
    private const val JPEG_APP13 = 0xFFED
    private const val JPEG_SOS = 0xFFDA
    private const val JPEG_LENGTH_SIZE = 2
    private const val MARKER_PREFIX = 0xFF

    private const val PNG_SIGNATURE_SIZE = 8
    private const val PNG_CRC_SIZE = 4L
    private const val PNG_LAST_CHUNK = "IEND"
    private const val FOUR_CC_SIZE = 4
    private const val WEBP_TAG_OFFSET = 8
    private const val RIFF_CHUNK_HEADER_SIZE = 8

    private val HEIF_EXTENSIONS = setOf("heic", "heif", "avif")

    /** Metadata behind [path]: a local path or a `content://` URI. Any other path carries none. */
    fun read(context: Context, path: String): ImageMetadata = when {
        path.startsWith("content://") -> guarded(path) {
            context.contentResolver.openInputStream(Uri.parse(path))?.use(::readStream) ?: ImageMetadata.EMPTY
        }

        path.startsWith("/") -> read(File(path))
        else -> ImageMetadata.EMPTY
    }

    fun read(file: File): ImageMetadata = guarded(file.path) {
        if (file.extension.lowercase() in HEIF_EXTENSIONS) readHeif(file) else file.inputStream().use(::readStream)
    }

    private inline fun guarded(path: String, block: () -> ImageMetadata): ImageMetadata =
        runCatching(block).getOrElse { error ->
            Timber.w(error, "Failed to read image metadata of %s", path)
            ImageMetadata.EMPTY
        }

    internal fun readStream(stream: InputStream): ImageMetadata {
        val buffered = stream.buffered()
        buffered.mark(SIGNATURE_SIZE)
        val signature = ByteArray(SIGNATURE_SIZE)
        val input = DataInputStream(buffered)
        input.readFully(signature)
        buffered.reset()
        return when {
            ByteBuffer.wrap(signature).getShort().toInt() and UNSIGNED_SHORT_MASK == JPEG_SOI -> readJpeg(input)
            signature.startsWithAscii("PNG", offset = 1) -> readPng(input)
            signature.startsWithAscii("WEBP", offset = WEBP_TAG_OFFSET) -> readWebp(input)
            else -> ImageMetadata.EMPTY
        }
    }

    private fun readJpeg(input: DataInputStream): ImageMetadata {
        var exif: ByteArray? = null
        var xmp: ByteArray? = null
        var iptc: ByteArray? = null
        input.readUnsignedShort()
        var marker = input.readUnsignedShort()
        while (marker != JPEG_SOS && marker ushr BITS_PER_BYTE == MARKER_PREFIX) {
            val payload = ByteArray(input.readUnsignedShort() - JPEG_LENGTH_SIZE).also(input::readFully)
            when {
                marker == JPEG_APP1 && exif == null && payload.startsWithAscii(ImageMetadata.EXIF_PREFIX) ->
                    exif = payload.withoutExifPrefix()

                marker == JPEG_APP1 && payload.startsWithAscii(XMP_JPEG_PREFIX) ->
                    xmp = payload.copyOfRange(XMP_JPEG_PREFIX.length, payload.size)

                marker == JPEG_APP13 -> iptc = iptc ?: PhotoshopResources.readIptc(payload)
            }
            marker = input.readUnsignedShort()
        }
        return ImageMetadata(exif, xmp, iptc)
    }

    private fun readPng(input: DataInputStream): ImageMetadata {
        var exif: ByteArray? = null
        var xmp: ByteArray? = null
        var time: ByteArray? = null
        input.skipFully(PNG_SIGNATURE_SIZE.toLong())
        var type = ""
        while (type != PNG_LAST_CHUNK) {
            val length = input.readInt().toLong()
            type = input.readFourCc()
            when (type) {
                "eXIf" -> exif = input.readBlock(length).withoutExifPrefix()
                "iTXt" -> xmp = xmpOfTextChunk(input.readBlock(length)) ?: xmp
                PngTimeChunk.TYPE -> time = input.readBlock(length).takeIf { it.size == PngTimeChunk.DATA_SIZE }
                else -> input.skipFully(length)
            }
            input.skipFully(PNG_CRC_SIZE)
        }
        return ImageMetadata(exif, xmp, pngTime = time)
    }

    // Only an uncompressed packet with empty language fields, the one form the XMP specification allows.
    private fun xmpOfTextChunk(chunk: ByteArray): ByteArray? =
        if (chunk.startsWithAscii(XMP_PNG_PREFIX)) chunk.copyOfRange(XMP_PNG_PREFIX.length, chunk.size) else null

    private fun readWebp(input: DataInputStream): ImageMetadata {
        var exif: ByteArray? = null
        var xmp: ByteArray? = null
        input.readFourCc()
        var left = input.readLittleEndianInt() - FOUR_CC_SIZE
        input.readFourCc()
        while (left >= RIFF_CHUNK_HEADER_SIZE) {
            val type = input.readFourCc()
            val length = input.readLittleEndianInt()
            when (type) {
                "EXIF" -> exif = input.readBlock(length).withoutExifPrefix()
                "XMP " -> xmp = input.readBlock(length)
                else -> input.skipFully(length)
            }
            input.skipFully(length and 1L)
            left -= RIFF_CHUNK_HEADER_SIZE + length + (length and 1L)
        }
        return ImageMetadata(exif, xmp)
    }

    private fun readHeif(file: File): ImageMetadata {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return ImageMetadata.EMPTY
        val retriever = MediaMetadataRetriever()
        val range = try {
            retriever.setDataSource(file.path)
            val offset = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_EXIF_OFFSET)?.toLongOrNull()
            val length = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_EXIF_LENGTH)?.toIntOrNull()
            if (offset != null && length != null && length in 1..MAX_BLOCK_SIZE) offset to length else null
        } finally {
            retriever.release()
        }
        val block = range?.let { (offset, length) ->
            RandomAccessFile(file, "r").use { source ->
                source.seek(offset)
                ByteArray(length).also(source::readFully)
            }
        }
        return ImageMetadata(exif = block?.withoutExifPrefix())
    }

    private fun DataInputStream.readFourCc(): String =
        String(ByteArray(FOUR_CC_SIZE).also(::readFully), Charsets.ISO_8859_1)

    private fun DataInputStream.readLittleEndianInt(): Long =
        Integer.reverseBytes(readInt()).toLong()

    private fun DataInputStream.readBlock(length: Long): ByteArray {
        if (length !in 0..MAX_BLOCK_SIZE) throw IOException("Metadata block of $length bytes")
        return ByteArray(length.toInt()).also(::readFully)
    }

    private fun DataInputStream.skipFully(count: Long) {
        var left = count
        while (left > 0) {
            val skipped = skip(left)
            if (skipped > 0) {
                left -= skipped
            } else {
                readByte()
                left--
            }
        }
    }
}

internal const val XMP_JPEG_PREFIX = "http://ns.adobe.com/xap/1.0/\u0000"
internal const val XMP_PNG_PREFIX = "XML:com.adobe.xmp\u0000\u0000\u0000\u0000\u0000"

/** The Photoshop resource list of a JPEG `APP13` segment, reduced to its IPTC record. */
internal object PhotoshopResources {

    private const val SEGMENT_PREFIX = "Photoshop 3.0\u0000"
    private const val RESOURCE_TYPE = "8BIM"
    private const val IPTC_ID = 0x0404
    private const val UNSIGNED_SHORT_MASK = 0xFFFF
    private const val UNSIGNED_BYTE_MASK = 0xFF

    fun readIptc(segment: ByteArray): ByteArray? {
        if (!segment.startsWithAscii(SEGMENT_PREFIX)) return null
        val buffer = ByteBuffer.wrap(segment)
        buffer.position(SEGMENT_PREFIX.length)
        var iptc: ByteArray? = null
        while (iptc == null && segment.startsWithAscii(RESOURCE_TYPE, buffer.position())) {
            buffer.position(buffer.position() + RESOURCE_TYPE.length)
            val id = buffer.getShort().toInt() and UNSIGNED_SHORT_MASK
            val nameLength = buffer.get().toInt() and UNSIGNED_BYTE_MASK
            // The name with its length byte is padded to an even size, and so is the data.
            buffer.position(buffer.position() + nameLength + (nameLength + 1) % 2)
            val length = buffer.getInt()
            val start = buffer.position()
            if (id == IPTC_ID) iptc = segment.copyOfRange(start, start + length)
            buffer.position(minOf(start + length + length % 2, segment.size))
        }
        return iptc
    }

    fun writeIptc(iptc: ByteArray): ByteArray {
        val output = ByteArrayOutputStream()
        output.write((SEGMENT_PREFIX + RESOURCE_TYPE).toByteArray(Charsets.ISO_8859_1))
        val header = ByteBuffer.allocate(Short.SIZE_BYTES + Short.SIZE_BYTES + Int.SIZE_BYTES)
            .putShort(IPTC_ID.toShort())
            .putShort(0)
            .putInt(iptc.size)
        output.write(header.array())
        output.write(iptc)
        if (iptc.size % 2 != 0) output.write(0)
        return output.toByteArray()
    }
}
