package com.sza.fastmediasorter.data.link.streaming

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import com.sza.fastmediasorter.core.log.LinkDownloadTrace
import java.io.File
import java.nio.ByteBuffer
import javax.inject.Inject
import javax.inject.Singleton

/**
 * S0116 §5.1 pillar I (sample-copy remux to MP4).
 *
 * Reads compressed samples from each segment file via [MediaExtractor] and writes
 * them into a single MP4 via [MediaMuxer] without re-encoding. Supported sample
 * MIMEs (sample-copy is codec-agnostic but `MediaMuxer` only accepts these into
 * MPEG-4 containers):
 *
 * - Video: `video/avc`, `video/hevc`, `video/av01`.
 * - Audio: `audio/mp4a-latm` (AAC), `audio/raw`.
 *
 * Any other MIME → terminate with [RemuxResult.MuxFailed]; the caller surfaces a
 * `PipelineOutcome.MuxFailed(codec)` toast. No partial MP4 is produced.
 *
 * Success means the file was finalized and then accepted by [SavedMp4Verifier].
 */
@Singleton
class MediaMuxerRemuxer @Inject constructor() {

    fun remux(bundle: SegmentBundle, outputFile: File): RemuxResult {
        if (bundle.segmentFiles.isEmpty()) {
            return RemuxResult.MuxFailed(codec = "no_segments")
        }
        if (outputFile.exists()) outputFile.delete()
        outputFile.parentFile?.mkdirs()

        val muxer = try {
            MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        } catch (t: Throwable) {
            return RemuxResult.MuxFailed(codec = "muxer_init_failed:${t.message ?: t::class.simpleName}")
        }
        val session = MuxSession(muxer)
        return try {
            session.run(bundle.segmentFiles) ?: SavedMp4Verifier.verify(outputFile, session.trackCount)
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            RemuxResult.MuxFailed(codec = "remux_runtime_failed:${t::class.simpleName}")
        } finally {
            session.close()
        }
    }

    /** One output file: the tracks of every input are registered first, then samples are copied. */
    private class MuxSession(private val muxer: MediaMuxer) {
        private val buffer = ByteBuffer.allocate(BUFFER_BYTES)
        private var started = false
        private var videoTrack = NO_TRACK
        private var audioTrack = NO_TRACK
        private var aacSampleRate = 0

        val trackCount: Int get() = listOf(videoTrack, audioTrack).count { it != NO_TRACK }

        /** Returns a failure, or null once every sample is written and the file is finalized. */
        fun run(files: List<File>): RemuxResult.MuxFailed? {
            // MediaMuxer refuses addTrack after start(), and a stream with a separate audio
            // rendition arrives as a second file - so no sample is written before every file was read.
            val registrationFailure = files.firstNotNullOfOrNull(::registerTracks)
            if (registrationFailure == null && (videoTrack != NO_TRACK || audioTrack != NO_TRACK)) {
                muxer.start()
                started = true
            }
            val copied = if (started) files.map(::copySamples) else emptyList()
            val sampleCount = copied.sumOf { it.samples }
            val failure = registrationFailure
                ?: copied.firstNotNullOfOrNull { it.failure }
                ?: if (sampleCount == 0) RemuxResult.MuxFailed("no_samples") else null
            if (failure == null) {
                // stop() writes the MP4 index, so its failure is the failure of the whole save.
                started = false
                muxer.stop()
                LinkDownloadTrace.verbose(
                    "media-muxer-remuxer wrote samples=$sampleCount files=${files.size} " +
                        "video=${videoTrack != NO_TRACK} audio=${audioTrack != NO_TRACK}",
                )
            }
            return failure
        }

        fun close() {
            if (started) runCatching { muxer.stop() }
            runCatching { muxer.release() }
        }

        /** Returns a failure, or null once the supported tracks of [file] are known to the muxer. */
        private fun registerTracks(file: File): RemuxResult.MuxFailed? =
            withExtractor(file, onOpenFailure = { extractorFailure(file) }) { extractor ->
                var failure: RemuxResult.MuxFailed? = null
                for (i in 0 until extractor.trackCount) {
                    val format = extractor.getTrackFormat(i)
                    val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                    val isVideo = mime.startsWith("video/")
                    val isAudio = mime.startsWith("audio/")
                    when {
                        isVideo && mime !in SUPPORTED_VIDEO -> failure = RemuxResult.MuxFailed(codec = mime)
                        isAudio && mime !in SUPPORTED_AUDIO -> failure = RemuxResult.MuxFailed(codec = mime)
                        isVideo && videoTrack == NO_TRACK -> videoTrack = muxer.addTrack(format)
                        isAudio && audioTrack == NO_TRACK -> registerAudio(format, mime)
                    }
                    if (failure != null) break
                }
                failure
            }

        private fun registerAudio(format: MediaFormat, mime: String) {
            audioTrack = muxer.addTrack(format)
            if (mime == AAC_MIME && format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                aacSampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            }
        }

        private fun copySamples(file: File): CopyOutcome =
            withExtractor(file, onOpenFailure = { CopyOutcome(samples = 0, failure = extractorFailure(file)) }) {
                // The first track of each kind in this file feeds the muxer track of that kind.
                val trackMap = mutableMapOf<Int, Int>()
                for (i in 0 until it.trackCount) {
                    val mime = it.getTrackFormat(i).getString(MediaFormat.KEY_MIME).orEmpty()
                    val target = when {
                        mime.startsWith("video/") -> videoTrack
                        mime.startsWith("audio/") -> audioTrack
                        else -> NO_TRACK
                    }
                    if (target != NO_TRACK && target !in trackMap.values) {
                        trackMap[i] = target
                        it.selectTrack(i)
                    }
                }
                CopyOutcome(samples = writeSelectedSamples(it, trackMap), failure = null)
            }

        private fun writeSelectedSamples(extractor: MediaExtractor, trackMap: Map<Int, Int>): Int {
            val info = MediaCodec.BufferInfo()
            var count = 0
            while (true) {
                buffer.clear()
                val sampleSize = extractor.readSampleData(buffer, 0)
                if (sampleSize < 0) break
                val muxerTrack = trackMap[extractor.sampleTrackIndex]
                if (muxerTrack != null) {
                    // MediaExtractor.sampleFlags reports SAMPLE_FLAG_* constants, but
                    // MediaCodec.BufferInfo.flags expects BUFFER_FLAG_* constants. Translate the
                    // only one that matters for a sample-copy mux: keyframe. SAMPLE_FLAG_ENCRYPTED
                    // and SAMPLE_FLAG_PARTIAL_FRAME have no muxer equivalent and are dropped.
                    val flags = if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) {
                        MediaCodec.BUFFER_FLAG_KEY_FRAME
                    } else {
                        0
                    }
                    count += writeSample(muxerTrack, sampleSize, extractor.sampleTime, flags, info)
                }
                extractor.advance()
            }
            return count
        }

        /** Writes the sample held in [buffer]; returns how many MP4 samples it became. */
        private fun writeSample(
            track: Int,
            size: Int,
            timeUs: Long,
            flags: Int,
            info: MediaCodec.BufferInfo,
        ): Int {
            // The MPEG-TS extractor hands AAC over as a whole PES payload: one or more ADTS frames,
            // headers included, and MediaMuxer copies bytes as given. An MP4 sample must be one raw
            // frame, or no decoder plays the track - so the chain is split and each header dropped.
            val adts = if (track == audioTrack && aacSampleRate > 0) buffer.adtsPayloads(size) else null
            val ranges = adts ?: listOf(0 until size)
            ranges.forEachIndexed { frame, range ->
                // A later frame exists only in an ADTS chain, where the sample rate is known.
                val frameTimeUs = if (frame == 0) {
                    timeUs
                } else {
                    timeUs + frame * AAC_FRAME_SAMPLES * MICROS_PER_SECOND / aacSampleRate
                }
                info.set(range.first, range.last - range.first + 1, frameTimeUs, flags)
                muxer.writeSampleData(track, buffer, info)
            }
            return ranges.size
        }

        /** Opens [file] in a fresh extractor, runs [block] and always releases the extractor. */
        private inline fun <T> withExtractor(
            file: File,
            onOpenFailure: () -> T,
            block: (MediaExtractor) -> T,
        ): T {
            val extractor = MediaExtractor()
            try {
                val opened = runCatching { extractor.setDataSource(file.absolutePath) }.isSuccess
                return if (opened) block(extractor) else onOpenFailure()
            } finally {
                runCatching { extractor.release() }
            }
        }

        private fun extractorFailure(file: File) = RemuxResult.MuxFailed(codec = "extractor_failed:${file.name}")
    }

    private class CopyOutcome(val samples: Int, val failure: RemuxResult.MuxFailed?)

    private companion object {
        const val BUFFER_BYTES = 1 * 1024 * 1024 // 1 MiB reusable sample buffer.
        const val NO_TRACK = -1
        const val AAC_MIME = "audio/mp4a-latm"
        const val AAC_FRAME_SAMPLES = 1024L
        const val MICROS_PER_SECOND = 1_000_000L
        const val ADTS_HEADER_BYTES = 7
        val SUPPORTED_VIDEO = setOf("video/avc", "video/hevc", "video/av01")
        val SUPPORTED_AUDIO = setOf(AAC_MIME, "audio/raw")

        /**
         * Payload ranges of the ADTS frames that fill the first [size] bytes exactly, or null when
         * those bytes are not such a chain - raw AAC, as an fMP4 segment carries it, stays whole.
         */
        fun ByteBuffer.adtsPayloads(size: Int): List<IntRange>? {
            val payloads = mutableListOf<IntRange>()
            var offset = 0
            var chained = true
            while (chained && offset + ADTS_HEADER_BYTES <= size) {
                val headerBytes = adtsHeaderBytes(offset)
                val frameBytes = adtsFrameBytes(offset)
                chained = headerBytes > 0 && frameBytes > headerBytes && offset + frameBytes <= size
                if (chained) {
                    payloads += (offset + headerBytes) until (offset + frameBytes)
                    offset += frameBytes
                }
            }
            return payloads.takeIf { chained && offset == size && it.isNotEmpty() }
        }

        /**
         * ADTS header (ISO/IEC 14496-3, 1.A.3.2): a 12-bit sync word, layer 00, then
         * protection_absent as the low bit of byte 1 - a CRC adds two bytes to the header.
         * Returns the header length, or 0 when no ADTS header starts at [offset].
         * The literals here and in [adtsFrameBytes] are that bit layout, read as the standard writes it.
         */
        @Suppress("MagicNumber")
        private fun ByteBuffer.adtsHeaderBytes(offset: Int): Int {
            val second = get(offset + 1).toInt() and 0xFF
            return when {
                (get(offset).toInt() and 0xFF) != 0xFF || (second and 0xF6) != 0xF0 -> 0
                (second and 0x01) != 0 -> ADTS_HEADER_BYTES
                else -> ADTS_HEADER_BYTES + 2
            }
        }

        /** The 13-bit aac_frame_length of the ADTS header at [offset]: header and payload together. */
        @Suppress("MagicNumber")
        private fun ByteBuffer.adtsFrameBytes(offset: Int): Int =
            ((get(offset + 3).toInt() and 0x03) shl 11) or
                ((get(offset + 4).toInt() and 0xFF) shl 3) or
                ((get(offset + 5).toInt() and 0xFF) ushr 5)
    }
}

sealed interface RemuxResult {
    /** [videoShortSidePx] is null when the file has no video track. */
    data class Success(val file: File, val videoShortSidePx: Int? = null) : RemuxResult
    data class MuxFailed(val codec: String) : RemuxResult
}
