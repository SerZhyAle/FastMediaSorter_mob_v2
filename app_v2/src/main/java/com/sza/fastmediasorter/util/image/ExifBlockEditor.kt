package com.sza.fastmediasorter.util.image

import timber.log.Timber
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Corrects an EXIF TIFF block in place. The block is patched rather than rebuilt so that maker notes,
 * whose offsets count from the block start, and non-ASCII captions survive byte for byte;
 * `ExifInterface.setAttribute` stores text as ASCII and would lose both.
 */
internal object ExifBlockEditor {

    private const val IFD0_POINTER_OFFSET = 4
    private const val TIFF_MAGIC_OFFSET = 2
    private const val TIFF_MAGIC = 42
    private const val COUNT_SIZE = 2
    private const val ENTRY_SIZE = 12
    private const val POINTER_SIZE = 4
    private const val ENTRY_TYPE_OFFSET = 2
    private const val ENTRY_VALUE_OFFSET = 8
    private const val UNSIGNED_SHORT_MASK = 0xFFFF
    private const val TYPE_SHORT = 3
    private const val TYPE_LONG = 4

    private const val TAG_IMAGE_WIDTH = 0x0100
    private const val TAG_IMAGE_LENGTH = 0x0101
    private const val TAG_ORIENTATION = 0x0112
    private const val TAG_THUMBNAIL_OFFSET = 0x0201
    private const val TAG_THUMBNAIL_LENGTH = 0x0202
    private const val TAG_EXIF_IFD = 0x8769
    private const val TAG_DATE_TIME_ORIGINAL = 0x9003
    private const val TAG_PIXEL_X_DIMENSION = 0xA002
    private const val TAG_PIXEL_Y_DIMENSION = 0xA003
    private const val DATE_TIME_LENGTH = 19

    /** The `DateTimeOriginal` text of [block], or null when it has none or is not a readable TIFF block. */
    fun dateTimeOriginal(block: ByteArray): String? = runCatching {
        val tiff = open(block)
        readNumber(tiff, tiff.getInt(IFD0_POINTER_OFFSET), TAG_EXIF_IFD)
            ?.let { exifIfd -> findEntry(tiff, exifIfd, TAG_DATE_TIME_ORIGINAL) }
            ?.let { entry ->
                val offset = tiff.getInt(entry + ENTRY_VALUE_OFFSET)
                String(block, offset, DATE_TIME_LENGTH, Charsets.US_ASCII)
            }
    }.getOrElse { error ->
        Timber.w(error, "Donor EXIF is unreadable, no capture time is taken from it")
        null
    }

    /**
     * Removes `Orientation` and the embedded thumbnail and writes the new pixel dimensions.
     * @return null when [block] is not a readable TIFF block: corrupt donor metadata is dropped, never
     *   a reason to fail the save.
     */
    fun forUprightPixels(block: ByteArray, width: Int, height: Int): ByteArray? = runCatching {
        val tiff = open(block.copyOf())
        val ifd0 = tiff.getInt(IFD0_POINTER_OFFSET)
        dropThumbnail(tiff, ifd0)
        removeEntry(tiff, ifd0, TAG_ORIENTATION)
        setNumber(tiff, ifd0, TAG_IMAGE_WIDTH, width)
        setNumber(tiff, ifd0, TAG_IMAGE_LENGTH, height)
        readNumber(tiff, ifd0, TAG_EXIF_IFD)?.let { exifIfd ->
            setNumber(tiff, exifIfd, TAG_PIXEL_X_DIMENSION, width)
            setNumber(tiff, exifIfd, TAG_PIXEL_Y_DIMENSION, height)
        }
        tiff.array()
    }.getOrElse { error ->
        Timber.w(error, "Donor EXIF is unreadable, saving the edit without it")
        null
    }

    private fun open(block: ByteArray): ByteBuffer {
        val order = when {
            block.startsWithAscii("II") -> ByteOrder.LITTLE_ENDIAN
            block.startsWithAscii("MM") -> ByteOrder.BIG_ENDIAN
            else -> throw IllegalArgumentException("Not a TIFF block")
        }
        val tiff = ByteBuffer.wrap(block).order(order)
        require(tiff.getShort(TIFF_MAGIC_OFFSET).toInt() == TIFF_MAGIC) { "Not a TIFF block" }
        return tiff
    }

    private fun entryCount(tiff: ByteBuffer, ifd: Int): Int = tiff.getShort(ifd).toInt() and UNSIGNED_SHORT_MASK

    private fun directoryEnd(tiff: ByteBuffer, ifd: Int): Int = ifd + COUNT_SIZE + entryCount(tiff, ifd) * ENTRY_SIZE

    private fun findEntry(tiff: ByteBuffer, ifd: Int, tag: Int): Int? =
        (0 until entryCount(tiff, ifd))
            .map { ifd + COUNT_SIZE + it * ENTRY_SIZE }
            .firstOrNull { tiff.getShort(it).toInt() and UNSIGNED_SHORT_MASK == tag }

    private fun readNumber(tiff: ByteBuffer, ifd: Int, tag: Int): Int? {
        val entry = findEntry(tiff, ifd, tag) ?: return null
        return when (tiff.getShort(entry + ENTRY_TYPE_OFFSET).toInt()) {
            TYPE_SHORT -> tiff.getShort(entry + ENTRY_VALUE_OFFSET).toInt() and UNSIGNED_SHORT_MASK
            else -> tiff.getInt(entry + ENTRY_VALUE_OFFSET)
        }
    }

    private fun setNumber(tiff: ByteBuffer, ifd: Int, tag: Int, value: Int) {
        val entry = findEntry(tiff, ifd, tag) ?: return
        when (tiff.getShort(entry + ENTRY_TYPE_OFFSET).toInt()) {
            TYPE_SHORT -> tiff.putShort(entry + ENTRY_VALUE_OFFSET, value.toShort())
            TYPE_LONG -> tiff.putInt(entry + ENTRY_VALUE_OFFSET, value)
        }
    }

    private fun removeEntry(tiff: ByteBuffer, ifd: Int, tag: Int) {
        val entry = findEntry(tiff, ifd, tag) ?: return
        val bytes = tiff.array()
        val end = minOf(directoryEnd(tiff, ifd) + POINTER_SIZE, bytes.size)
        val next = entry + ENTRY_SIZE
        System.arraycopy(bytes, next, bytes, entry, end - next)
        bytes.fill(0, end - ENTRY_SIZE, end)
        tiff.putShort(ifd, (entryCount(tiff, ifd) - 1).toShort())
    }

    private fun dropThumbnail(tiff: ByteBuffer, ifd0: Int) {
        val pointer = directoryEnd(tiff, ifd0)
        val thumbnailIfd = if (pointer + POINTER_SIZE <= tiff.capacity()) tiff.getInt(pointer) else 0
        if (thumbnailIfd == 0) return
        tiff.putInt(pointer, 0)
        // The pointer is already gone, so a broken thumbnail directory costs nothing but these bytes.
        if (thumbnailIfd !in 0..tiff.capacity() - COUNT_SIZE) return
        val start = readNumber(tiff, thumbnailIfd, TAG_THUMBNAIL_OFFSET) ?: 0
        val length = readNumber(tiff, thumbnailIfd, TAG_THUMBNAIL_LENGTH) ?: 0
        if (start > thumbnailIfd && length > 0) {
            tiff.array().fill(0, start, minOf(start.toLong() + length, tiff.capacity().toLong()).toInt())
        }
        tiff.array().fill(0, thumbnailIfd, minOf(directoryEnd(tiff, thumbnailIfd), tiff.capacity()))
    }
}
