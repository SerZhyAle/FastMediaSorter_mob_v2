package com.sza.fastmediasorter.data.link.streaming

import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import com.sza.fastmediasorter.domain.usecase.link.streaming.PipelineOutcome
import com.sza.fastmediasorter.domain.usecase.link.streaming.StreamRefusal
import java.io.IOException

/**
 * Ends a stream save with [outcome]. An [IOException] because it is thrown from inside Media3 loading
 * code, which passes I/O failures through and may wrap anything else.
 */
internal class StreamRefusedException(val outcome: PipelineOutcome) : IOException("stream save refused: $outcome") {
    constructor(reason: StreamRefusal) : this(PipelineOutcome.Refused(reason))
}

/** Upper bounds of one stream save: manifest size, segment count, wall-clock time and free storage. */
internal class StreamFetchBudget(
    private val usableSpace: () -> Long,
    private val nowMs: () -> Long,
) {
    private val deadlineMs = nowMs() + MAX_FETCH_MS

    fun checkManifestBytes(bytesRead: Long) {
        if (bytesRead > MAX_MANIFEST_BYTES) throw StreamRefusedException(StreamRefusal.TOO_LONG)
        checkDeadline()
    }

    fun checkSegmentCount(count: Long) {
        if (count > MAX_SEGMENTS_PER_STREAM) throw StreamRefusedException(StreamRefusal.TOO_LONG)
    }

    fun checkMediaBytes(downloadedBytes: Long) {
        // The segment cache, the assembled streams and the MP4 exist at the same time, so what was
        // downloaded must fit on the storage twice more.
        if (usableSpace() < downloadedBytes * COPIES_STILL_TO_WRITE + RESERVE_BYTES) {
            throw StreamRefusedException(StreamRefusal.NO_SPACE)
        }
        checkDeadline()
    }

    private fun checkDeadline() {
        if (nowMs() > deadlineMs) throw StreamRefusedException(StreamRefusal.TIME_LIMIT)
    }

    companion object {
        const val MAX_MANIFEST_BYTES = 16L * 1024L * 1024L
        const val MAX_SEGMENTS_PER_STREAM = 20_000L
        const val MAX_FETCH_MS = 4L * 60L * 60L * 1000L
        const val RESERVE_BYTES = 64L * 1024L * 1024L
        private const val COPIES_STILL_TO_WRITE = 2L
    }
}

/** Applies the manifest size and time bounds of [budget] to everything read through [delegate]. */
@UnstableApi
internal class BoundedManifestDataSource(
    private val delegate: DataSource,
    private val budget: StreamFetchBudget,
) : DataSource by delegate {
    private var bytesRead = 0L

    override fun open(dataSpec: DataSpec): Long {
        bytesRead = 0L
        return delegate.open(dataSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val read = delegate.read(buffer, offset, length)
        if (read > 0) {
            bytesRead += read
            budget.checkManifestBytes(bytesRead)
        }
        return read
    }

    override fun getResponseHeaders(): Map<String, List<String>> = delegate.responseHeaders
}

private const val MAX_CAUSE_DEPTH = 8

private fun Throwable.causeChain(): Sequence<Throwable> = generateSequence(this) { it.cause }.take(MAX_CAUSE_DEPTH)

internal fun Throwable.findStreamRefusal(): StreamRefusedException? =
    causeChain().filterIsInstance<StreamRefusedException>().firstOrNull()

/**
 * The failure as type names. Media3 parser messages quote manifest lines, and those carry signed segment
 * URLs, so only this package's own messages are repeated.
 */
@UnstableApi
internal fun Throwable.describeWithoutUrls(): String = causeChain().joinToString(" < ") { link ->
    when (link) {
        is StreamingDownloadException -> link.message.orEmpty()
        is HttpDataSource.InvalidResponseCodeException -> "http ${link.responseCode}"
        else -> link::class.java.simpleName
    }
}
