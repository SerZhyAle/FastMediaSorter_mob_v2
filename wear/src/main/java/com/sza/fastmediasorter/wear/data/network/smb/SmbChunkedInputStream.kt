package com.sza.fastmediasorter.wear.data.network.smb

import androidx.annotation.WorkerThread
import com.hierynomus.smbj.share.File
import java.io.InputStream

private const val BYTE_MASK = 0xFF

/**
 * FMSAND-4490: reads [file] by offset and asks the server for no more than the caller's buffer holds.
 *
 * The library's own stream fills a whole read buffer of the server per request, often a megabyte, and hands out nothing
 * before all of it is there. Over the Bluetooth proxy that is seconds of silence for a track that could already start.
 */
internal class SmbChunkedInputStream(private val file: File) : InputStream() {

    private var position = 0L

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and BYTE_MASK
    }

    @WorkerThread
    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        val count = file.read(b, position, off, len)
        if (count > 0) position += count
        return count
    }

    @WorkerThread
    override fun close() = file.close()
}
