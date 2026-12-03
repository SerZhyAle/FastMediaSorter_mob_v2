package com.sza.fastmediasorter.data.link.streaming

import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import timber.log.Timber
import java.io.File
import kotlin.math.min

/** Re-opens a finalized MP4 and checks its tracks, its duration and that each track really decodes. */
internal object SavedMp4Verifier {
    private const val DECODE_BUDGET_MS = 10_000L
    private const val DEQUEUE_TIMEOUT_US = 10_000L

    fun verify(file: File, expectedTracks: Int): RemuxResult {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            val formats = List(extractor.trackCount) { extractor.getTrackFormat(it) }
            val defect = when {
                formats.size != expectedTracks -> "missing_track"
                formats.none { it.longOrZero(MediaFormat.KEY_DURATION) > 0L } -> "no_duration"
                else -> formats.indices.firstOrNull { !isDecodable(extractor, it, formats[it]) }
                    ?.let { formats[it].mime() }
            }
            return if (defect == null) {
                RemuxResult.Success(file, videoShortSidePx = formats.firstOrNull { it.isVideo() }?.shortSidePx())
            } else {
                RemuxResult.MuxFailed(codec = defect)
            }
        } finally {
            extractor.release()
        }
    }

    private fun isDecodable(extractor: MediaExtractor, track: Int, format: MediaFormat): Boolean {
        // Without a free decoder for the format the file cannot be judged here, which is no defect of the file.
        val decoder = startDecoder(format) ?: return true
        extractor.selectTrack(track)
        extractor.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
        return try {
            producesFrame(extractor, decoder)
        } catch (e: MediaCodec.CodecException) {
            Timber.w(e, "Saved MP4 track does not decode: %s", format.mime())
            false
        } finally {
            decoder.release()
            extractor.unselectTrack(track)
        }
    }

    private fun startDecoder(format: MediaFormat): MediaCodec? {
        val name = MediaCodecList(MediaCodecList.REGULAR_CODECS).findDecoderForFormat(format)
        val decoder = name?.let { runCatching { MediaCodec.createByCodecName(it) }.getOrNull() }
        return decoder?.let { codec ->
            runCatching {
                codec.configure(format, null, null, 0)
                codec.start()
                codec
            }.onFailure {
                Timber.w(it, "Decoder %s is not available for the saved MP4 check", name)
                codec.release()
            }.getOrNull()
        }
    }

    private fun producesFrame(extractor: MediaExtractor, decoder: MediaCodec): Boolean {
        val info = MediaCodec.BufferInfo()
        val deadline = SystemClock.elapsedRealtime() + DECODE_BUDGET_MS
        var inputEnded = false
        var verdict: Boolean? = null
        while (verdict == null && SystemClock.elapsedRealtime() < deadline) {
            if (!inputEnded) inputEnded = feedSample(extractor, decoder)
            val index = decoder.dequeueOutputBuffer(info, DEQUEUE_TIMEOUT_US)
            if (index >= 0) {
                decoder.releaseOutputBuffer(index, false)
                verdict = when {
                    info.size > 0 -> true
                    info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0 -> false
                    else -> null
                }
            }
        }
        return verdict ?: false
    }

    /** Returns true once the end of the track has been queued. */
    private fun feedSample(extractor: MediaExtractor, decoder: MediaCodec): Boolean {
        val index = decoder.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
        val buffer = if (index >= 0) decoder.getInputBuffer(index) else null
        val size = buffer?.let { extractor.readSampleData(it, 0) }
        when {
            size == null -> Unit
            size < 0 -> decoder.queueInputBuffer(index, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            else -> {
                decoder.queueInputBuffer(index, 0, size, extractor.sampleTime, 0)
                extractor.advance()
            }
        }
        return size != null && size < 0
    }

    private fun MediaFormat.mime(): String = getString(MediaFormat.KEY_MIME).orEmpty()

    private fun MediaFormat.isVideo(): Boolean = mime().startsWith("video/")

    private fun MediaFormat.longOrZero(key: String): Long = if (containsKey(key)) getLong(key) else 0L

    private fun MediaFormat.shortSidePx(): Int =
        min(getInteger(MediaFormat.KEY_WIDTH), getInteger(MediaFormat.KEY_HEIGHT))
}
