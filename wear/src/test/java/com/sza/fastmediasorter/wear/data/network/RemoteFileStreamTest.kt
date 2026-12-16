package com.sza.fastmediasorter.wear.data.network

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayInputStream

/**
 * FMSAND-4490: a transfer given up half way must drop its connection, because finishing it politely waits for the rest
 * of the file; a transfer read to its end must be finished, because only then does the session stay clean.
 */
class RemoteFileStreamTest {

    private var aborted = 0
    private var closed = 0

    private fun stream() = RemoteFileStream(
        source = object : ByteArrayInputStream(ByteArray(FILE_BYTES)) {
            override fun close() {
                closed++
            }
        },
        lengthBytes = FILE_BYTES.toLong(),
        abort = { aborted++ }
    )

    @Test
    fun `closed half way it drops the connection, once`() {
        val stream = stream()
        stream.read(ByteArray(FILE_BYTES / 2))

        stream.close()
        stream.close()

        assertEquals(1, aborted)
        assertEquals(0, closed)
    }

    @Test
    fun `closed at its end it finishes the transfer`() {
        val stream = stream()
        stream.readBytes()

        stream.close()

        assertEquals(0, aborted)
        assertEquals(1, closed)
    }

    private companion object {
        const val FILE_BYTES = 8
    }
}
