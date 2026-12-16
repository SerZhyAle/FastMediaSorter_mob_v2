package com.sza.fastmediasorter.wear.data.network

import java.io.FilterInputStream
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * FMSAND-4490: a remote file opened for a copy that may be given up half way.
 *
 * A normal close finishes the transfer - JSch drains the requests in flight, FTP waits for the server's last reply -
 * which is right at the end of the file and a long wait anywhere before it. Closed early, this stream calls [abort]
 * instead, which drops the connection and wakes a read that is blocked on it in another thread.
 *
 * @param lengthBytes what the server itself says the file holds, null when it gives no answer
 */
class RemoteFileStream(
    source: InputStream,
    val lengthBytes: Long?,
    private val abort: () -> Unit
) : FilterInputStream(source) {

    @Volatile
    private var atEnd = false
    private val closed = AtomicBoolean()

    override fun read(): Int = super.read().also(::noteEnd)

    override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also(::noteEnd)

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        if (atEnd) super.close() else abort()
    }

    private fun noteEnd(result: Int) {
        if (result < 0) atEnd = true
    }
}
