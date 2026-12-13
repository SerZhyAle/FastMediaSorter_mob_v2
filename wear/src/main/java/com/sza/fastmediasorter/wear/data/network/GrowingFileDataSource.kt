package com.sza.fastmediasorter.wear.data.network

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import com.sza.fastmediasorter.wear.util.GrowingFile
import timber.log.Timber
import java.io.EOFException
import java.io.RandomAccessFile

/**
 * FMSAND-4490: reads a cache file the download is still writing.
 *
 * The library's own file source takes the present size of a file for its end, so it would play the first seconds of a
 * partly copied track and stop. This one answers with the length the server declared and waits for bytes that have not
 * arrived, which is also what makes a seek past the copied part a pause and not an end.
 */
@OptIn(UnstableApi::class)
internal class GrowingFileDataSource(private val content: GrowingFile) : BaseDataSource(false) {

    private var openedUri: Uri? = null
    private var input: RandomAccessFile? = null
    private var position = 0L
    private var bytesRemaining = 0L
    private var transferring = false

    override fun open(dataSpec: DataSpec): Long {
        openedUri = dataSpec.uri
        transferInitializing(dataSpec)
        Timber.d("FMSAND-4490: read from byte ${dataSpec.position}, copied ${content.copiedBytes}")
        val available = content.awaitLength() - dataSpec.position
        if (available < 0) {
            throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        }
        val file = RandomAccessFile(content.file, "r")
        input = file
        file.seek(dataSpec.position)
        position = dataSpec.position
        bytesRemaining = if (dataSpec.length == C.LENGTH_UNSET.toLong()) available else dataSpec.length
        transferring = true
        transferStarted(dataSpec)
        return bytesRemaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val ready = if (bytesRemaining == 0L) 0L else content.awaitAvailable(position)
        return if (ready == 0L) {
            C.RESULT_END_OF_INPUT
        } else {
            readReady(buffer, offset, minOf(length.toLong(), bytesRemaining, ready).toInt())
        }
    }

    private fun readReady(buffer: ByteArray, offset: Int, wanted: Int): Int {
        val count = checkNotNull(input) { "read before open" }.read(buffer, offset, wanted)
        // The writer reported these bytes, so their absence is a damaged cache and never the end of the track.
        if (count < 0) throw EOFException("The cached copy is shorter than what was written to it")
        position += count
        bytesRemaining -= count
        bytesTransferred(count)
        return count
    }

    override fun getUri(): Uri? = openedUri

    override fun close() {
        openedUri = null
        try {
            input?.close()
        } finally {
            input = null
            if (transferring) {
                transferring = false
                transferEnded()
            }
        }
    }
}
