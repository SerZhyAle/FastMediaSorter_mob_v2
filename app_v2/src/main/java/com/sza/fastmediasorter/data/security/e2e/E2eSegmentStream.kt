package com.sza.fastmediasorter.data.security.e2e

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PushbackInputStream

/** A sealed clipboard stream that did not open: a failed tag, a missing last segment or a short read. */
class E2eSegmentException(message: String) : IOException(message)

/**
 * The bytes of a sealed clipboard value (contract item DN): 64 KiB segments, each under AES-256-GCM
 * with the value key, the nonce being the segment index followed by a last-segment flag (the STREAM
 * construction), so truncation, reordering and appending all fail a tag.
 */
object E2eSegmentStream {

    const val SEGMENT_SIZE = 65536

    /** Fixed sealed stride for every non-final segment (64 KiB clear + 16-byte GCM tag, item JC). */
    const val SEALED_SEGMENT_SIZE = SEGMENT_SIZE + E2eAead.TAG_LENGTH
    private const val INDEX_LENGTH = 11
    private const val VALUE_KEY_LENGTH = 32
    private const val LAST_FLAG: Byte = 0x01
    private const val NOT_LAST_FLAG: Byte = 0x00
    private val VALUE_KEY_INFO = E2eBytes.ascii("fmsx-e2e-v1 clipboard")
    private val TICKET_VALUE_KEY_INFO = E2eBytes.ascii("fmsx-e2e-v1 ticket")
    private val FILE_VALUE_KEY_INFO = E2eBytes.ascii("fmsx-e2e-v1 file")

    fun valueKey(contentKey: ByteArray): ByteArray = E2eKdf.derive(contentKey, VALUE_KEY_INFO, VALUE_KEY_LENGTH)

    fun ticketValueKey(contentKey: ByteArray): ByteArray =
        E2eKdf.derive(contentKey, TICKET_VALUE_KEY_INFO, VALUE_KEY_LENGTH)

    fun fileValueKey(contentKey: ByteArray): ByteArray =
        E2eKdf.derive(contentKey, FILE_VALUE_KEY_INFO, VALUE_KEY_LENGTH)

    fun segmentCount(clearSize: Long): Long {
        require(clearSize > 0) { "a sealed clipboard value is never empty" }
        return (clearSize + SEGMENT_SIZE - 1) / SEGMENT_SIZE
    }

    fun sealedSize(clearSize: Long): Long = clearSize + E2eAead.TAG_LENGTH * segmentCount(clearSize)

    /** Segment count for `file` transfers (1.36 item HU): 0 total clear bytes still emit 1 segment (`16` bytes). */
    fun fileSegmentCount(clearSize: Long): Long {
        require(clearSize >= 0) { "a file transfer clear size cannot be negative" }
        return if (clearSize == 0L) 1L else (clearSize + SEGMENT_SIZE - 1) / SEGMENT_SIZE
    }

    fun fileSealedSize(clearSize: Long): Long = clearSize + E2eAead.TAG_LENGTH * fileSegmentCount(clearSize)

    fun nonce(index: Long, last: Boolean): ByteArray =
        E2eBytes.concat(E2eBytes.i2osp(index, INDEX_LENGTH), byteArrayOf(if (last) LAST_FLAG else NOT_LAST_FLAG))

    /** Seals [input] to [output]; returns the number of clear bytes read. */
    fun seal(
        input: InputStream,
        output: OutputStream,
        valueKey: ByteArray,
        checkActive: () -> Unit = {},
        onProgress: (Long) -> Unit = {},
    ): Long {
        val initial = readSegment(input, SEGMENT_SIZE)
        require(initial.isNotEmpty()) { "a sealed clipboard value is never empty" }
        return sealSegments(initial, input, output, valueKey, checkActive, onProgress)
    }

    /** Seals a file-transfer stream [input] to [output], supporting a 0-byte payload as one 16-byte GCM tag. */
    fun sealFile(
        input: InputStream,
        output: OutputStream,
        valueKey: ByteArray,
        checkActive: () -> Unit = {},
        onProgress: (Long) -> Unit = {},
    ): Long {
        val initial = readSegment(input, SEGMENT_SIZE)
        return if (initial.isEmpty()) {
            checkActive()
            output.write(E2eAead.seal(valueKey, nonce(0L, true), ByteArray(0), initial))
            onProgress(0L)
            0L
        } else {
            sealSegments(initial, input, output, valueKey, checkActive, onProgress)
        }
    }

    private fun sealSegments(
        initial: ByteArray,
        input: InputStream,
        output: OutputStream,
        valueKey: ByteArray,
        checkActive: () -> Unit,
        onProgress: (Long) -> Unit,
    ): Long {
        var index = 0L
        var total = 0L
        var current = initial
        while (true) {
            checkActive()
            val next = readSegment(input, SEGMENT_SIZE)
            val last = next.isEmpty()
            output.write(E2eAead.seal(valueKey, nonce(index, last), ByteArray(0), current))
            total += current.size
            onProgress(total)
            if (last) {
                break
            }
            current = next
            index++
        }
        return total
    }

    /**
     * Opens [input] to [output]; returns the number of clear bytes written. Throws on any failed
     * segment - the caller discards everything it wrote, because nothing partial may be placed.
     */
    fun open(
        input: InputStream,
        output: OutputStream,
        valueKey: ByteArray,
        allowEmpty: Boolean = false,
        checkActive: () -> Unit = {},
    ): Long = openFromSegment(
        input = input,
        output = output,
        valueKey = valueKey,
        allowEmpty = allowEmpty,
        startSegmentIndex = 0L,
        onSegmentWritten = { _, _ -> },
        checkActive = checkActive,
    )

    /**
     * Opens [input] to [output] starting at sealed segment border [startSegmentIndex] (`k * SEALED_SEGMENT_SIZE`)
     * so segment nonce continuation matches `DEVICE-EXCHANGE` 1.45 item JD.
     */
    fun openFromSegment(
        input: InputStream,
        output: OutputStream,
        valueKey: ByteArray,
        allowEmpty: Boolean = false,
        startSegmentIndex: Long = 0L,
        onSegmentWritten: (nextSegmentIndex: Long, clearBytesWritten: Long) -> Unit = { _, _ -> },
        checkActive: () -> Unit = {},
    ): Long {
        require(startSegmentIndex >= 0L) { "startSegmentIndex cannot be negative" }
        val source = PushbackInputStream(input, 1)
        var index = startSegmentIndex
        var total = 0L
        var done = false
        while (!done) {
            checkActive()
            val sealed = readSegment(source, SEALED_SEGMENT_SIZE)
            done = if (sealed.size >= E2eAead.TAG_LENGTH) atEnd(source) else false
            if (isShortSegment(sealed.size, index, done, allowEmpty)) {
                throw E2eSegmentException("segment $index is missing or short")
            }
            val clear = E2eAead.open(valueKey, nonce(index, done), ByteArray(0), sealed)
                ?: throw E2eSegmentException("segment $index failed its tag")
            output.write(clear)
            total += clear.size
            index++
            if (!done && sealed.size == SEALED_SEGMENT_SIZE && clear.size == SEGMENT_SIZE) {
                onSegmentWritten(index, total)
            }
        }
        return total
    }

    private fun isShortSegment(size: Int, index: Long, done: Boolean, allowEmpty: Boolean): Boolean =
        when {
            size < E2eAead.TAG_LENGTH -> true
            size == E2eAead.TAG_LENGTH -> !(allowEmpty && index == 0L && done)
            else -> false
        }

    private fun atEnd(source: PushbackInputStream): Boolean {
        val next = source.read()
        if (next >= 0) {
            source.unread(next)
        }
        return next < 0
    }

    private fun readSegment(input: InputStream, size: Int): ByteArray {
        val buffer = ByteArray(size)
        var filled = 0
        while (filled < size) {
            val read = input.read(buffer, filled, size - filled)
            if (read < 0) {
                break
            }
            filled += read
        }
        return if (filled == size) buffer else buffer.copyOf(filled)
    }
}
