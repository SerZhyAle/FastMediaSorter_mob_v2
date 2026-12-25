package com.sza.fastmediasorter.data.trim

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.inspector.MetadataRetriever
import androidx.media3.transformer.Composition
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.domain.model.ClipMediaKind
import com.sza.fastmediasorter.domain.model.ClipTrimDefaults
import com.sza.fastmediasorter.domain.model.ClipTrimMetadata
import com.sza.fastmediasorter.domain.model.ClipTrimMode
import com.sza.fastmediasorter.domain.model.ClipTrimRequest
import com.sza.fastmediasorter.domain.trim.MediaClipTrimmer
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.math.abs

/**
 * Media clip trimmer supporting fast [MediaMuxer] sample-copy cuts when container and keyframe
 * geometry allow, and Media3 [Transformer] re-encoding fallback for frame-exact cuts.
 */
@Singleton
@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
class Media3ClipTrimmer @Inject constructor(
    @param:ApplicationContext private val context: Context,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) : MediaClipTrimmer {

    @Volatile
    private var activeTransformer: Transformer? = null

    @Volatile
    private var activeListener: Transformer.Listener? = null

    override suspend fun inspect(
        localFile: File,
        mediaKind: ClipMediaKind,
    ): Result<ClipTrimMetadata> = withContext(ioDispatcher) {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(localFile.absolutePath)
            val trackCount = extractor.trackCount
            if (trackCount <= 0) {
                return@withContext Result.failure(IllegalStateException("No media tracks found"))
            }
            val parsed = parseTracks(extractor, trackCount, mediaKind)
            val finalDurationMs = resolveDurationMs(localFile, parsed.maxDurationMs)
            val hasRequestedTrack = if (mediaKind == ClipMediaKind.VIDEO) {
                parsed.videoMime != null
            } else {
                parsed.audioMime != null
            }
            if (!hasRequestedTrack || finalDurationMs <= 0L) {
                return@withContext Result.failure(IllegalStateException("Unsupported or empty media"))
            }
            val keyframes = if (mediaKind == ClipMediaKind.VIDEO && parsed.videoTrackIndex >= 0) {
                sampleKeyframesMs(extractor, parsed.videoTrackIndex)
            } else {
                emptyList()
            }
            val extension = if (mediaKind == ClipMediaKind.VIDEO) VIDEO_EXT else AUDIO_EXT
            Result.success(
                ClipTrimMetadata(
                    durationMs = finalDurationMs,
                    supportsLosslessContainer = parsed.supportsLossless(mediaKind),
                    keyframePositionsMs = keyframes,
                    videoMimeType = parsed.videoMime,
                    audioMimeType = parsed.audioMime,
                    outputExtension = extension,
                    hasSubtitleTracks = mediaKind == ClipMediaKind.VIDEO && hasSubtitleTracks(localFile),
                )
            )
        } catch (e: IOException) {
            e.rethrowIfCancellation()
            Timber.w(e, "Media3ClipTrimmer: inspect IO failed")
            Result.failure(e)
        } catch (e: IllegalArgumentException) {
            e.rethrowIfCancellation()
            Timber.w(e, "Media3ClipTrimmer: inspect argument failed")
            Result.failure(e)
        } catch (e: IllegalStateException) {
            e.rethrowIfCancellation()
            Timber.w(e, "Media3ClipTrimmer: inspect state failed")
            Result.failure(e)
        } finally {
            extractor.release()
        }
    }

    // Asked through Media3 because the platform MediaExtractor does not list container subtitle
    // tracks on every API level, and a missed track means a silent loss in the export.
    private suspend fun hasSubtitleTracks(localFile: File): Boolean = try {
        MetadataRetriever.Builder(context, MediaItem.fromUri(Uri.fromFile(localFile))).build().use { retriever ->
            val future = retriever.retrieveTrackGroups()
            val groups = runInterruptible { future.get(TRACK_PROBE_TIMEOUT_SEC, TimeUnit.SECONDS) }
            (0 until groups.length).any { index ->
                MimeTypes.getTrackType(groups[index].getFormat(0).sampleMimeType) == C.TRACK_TYPE_TEXT
            }
        }
    } catch (e: ExecutionException) {
        Timber.w(e, "Media3ClipTrimmer: subtitle track probe failed")
        false
    } catch (e: TimeoutException) {
        Timber.w(e, "Media3ClipTrimmer: subtitle track probe timed out")
        false
    }

    override fun decideMode(
        metadata: ClipTrimMetadata,
        startMs: Long,
        mediaKind: ClipMediaKind,
    ): ClipTrimMode {
        val nearestKeyframeDelta = metadata.keyframePositionsMs
            .minOfOrNull { abs(it - startMs) }
            ?: Long.MAX_VALUE
        val withinTolerance = mediaKind == ClipMediaKind.AUDIO ||
            startMs <= ClipTrimDefaults.LOSSLESS_KEYFRAME_TOLERANCE_MS ||
            nearestKeyframeDelta <= ClipTrimDefaults.LOSSLESS_KEYFRAME_TOLERANCE_MS
        return if (metadata.supportsLosslessContainer && withinTolerance) {
            ClipTrimMode.LOSSLESS
        } else {
            ClipTrimMode.RE_ENCODE
        }
    }

    override suspend fun trim(
        request: ClipTrimRequest,
        mode: ClipTrimMode,
        onProgress: (Int) -> Unit,
    ): Result<ClipTrimMode> = when (mode) {
        ClipTrimMode.LOSSLESS -> trimLossless(request, onProgress)
        ClipTrimMode.RE_ENCODE -> trimReEncode(request, onProgress)
    }

    override fun cancel() {
        val mainHandler = Handler(Looper.getMainLooper())
        mainHandler.post {
            activeTransformer?.cancel()
            activeTransformer = null
            activeListener = null
        }
    }

    // MediaMetadataRetriever throws undocumented RuntimeException on corrupt or unsupported frames.
    @Suppress("TooGenericExceptionCaught")
    override suspend fun extractVideoThumbnails(
        localFile: File,
        count: Int,
        widthPx: Int,
        heightPx: Int,
    ): List<Bitmap> = withContext(ioDispatcher) {
        if (count <= 0 || widthPx <= 0 || heightPx <= 0) return@withContext emptyList()
        val retriever = MediaMetadataRetriever()
        val bitmaps = mutableListOf<Bitmap>()
        try {
            retriever.setDataSource(localFile.absolutePath)
            val durationMs = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_DURATION,
            )?.toLongOrNull() ?: 0L
            if (durationMs <= 0L) return@withContext emptyList()
            val durationUs = durationMs * US_PER_MS
            for (index in 0 until count) {
                currentCoroutineContext().ensureActive()
                val timeUs = (durationUs * index) / count.coerceAtLeast(1)
                val frame = retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                if (frame != null) {
                    val scaled = Bitmap.createScaledBitmap(frame, widthPx, heightPx, true)
                    if (scaled !== frame) frame.recycle()
                    bitmaps += scaled
                }
            }
            bitmaps
        } catch (e: RuntimeException) {
            e.rethrowIfCancellation()
            Timber.w(e, "Media3ClipTrimmer: thumbnail extraction runtime error")
            bitmaps
        } finally {
            retriever.release()
        }
    }

    override suspend fun extractAudioAmplitudes(
        localFile: File,
        bucketCount: Int,
    ): FloatArray = withContext(ioDispatcher) {
        if (bucketCount <= 0) return@withContext FloatArray(0)
        val extractor = MediaExtractor()
        val buckets = LongArray(bucketCount)
        // Only read on API 26-27, where MediaExtractor has no sampleSize and the sample must be copied out.
        val sampleBuffer by lazy { ByteBuffer.allocate(DEFAULT_BUFFER_SIZE_BYTES) }
        try {
            extractor.setDataSource(localFile.absolutePath)
            val audioIndex = findFirstTrackIndex(extractor, MIME_PREFIX_AUDIO)
            if (audioIndex < 0) return@withContext FloatArray(bucketCount) { MIN_BAR_HEIGHT }
            extractor.selectTrack(audioIndex)
            val format = extractor.getTrackFormat(audioIndex)
            val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) {
                format.getLong(MediaFormat.KEY_DURATION)
            } else {
                0L
            }
            if (durationUs <= 0L) return@withContext FloatArray(bucketCount) { MIN_BAR_HEIGHT }
            val stepUs = (durationUs / bucketCount.coerceAtLeast(1)).coerceAtLeast(1L)
            for (bucket in 0 until bucketCount) {
                currentCoroutineContext().ensureActive()
                extractor.seekTo(bucket * stepUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                val size = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    extractor.sampleSize
                } else {
                    extractor.readSampleData(sampleBuffer, 0).toLong()
                }
                if (size > 0L) buckets[bucket] = size
            }
            normalizeBuckets(buckets)
        } catch (e: IOException) {
            e.rethrowIfCancellation()
            Timber.w(e, "Media3ClipTrimmer: audio amplitude IO failed")
            FloatArray(bucketCount) { MIN_BAR_HEIGHT }
        } catch (e: IllegalStateException) {
            e.rethrowIfCancellation()
            Timber.w(e, "Media3ClipTrimmer: audio amplitude state failed")
            FloatArray(bucketCount) { MIN_BAR_HEIGHT }
        } finally {
            extractor.release()
        }
    }

    private suspend fun trimLossless(
        request: ClipTrimRequest,
        onProgress: (Int) -> Unit,
    ): Result<ClipTrimMode> = withContext(ioDispatcher) {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        try {
            extractor.setDataSource(request.sourceFile.absolutePath)
            val selectedTracks = selectTracksForLossless(extractor, request.mediaKind)
            if (selectedTracks.isEmpty()) {
                return@withContext Result.failure(IllegalStateException("No muxable tracks"))
            }
            val createdMuxer = MediaMuxer(
                request.outputFile.absolutePath,
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4,
            )
            muxer = createdMuxer
            applyOrientationHint(createdMuxer, request.sourceFile, request.mediaKind)
            val trackMap = mutableMapOf<Int, Int>()
            var maxBufferSize = DEFAULT_BUFFER_SIZE_BYTES
            for (trackIndex in selectedTracks) {
                val format = extractor.getTrackFormat(trackIndex)
                if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                    maxBufferSize = maxOf(maxBufferSize, format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE))
                }
                extractor.selectTrack(trackIndex)
                trackMap[trackIndex] = createdMuxer.addTrack(format)
            }
            createdMuxer.start()
            val startUs = request.startMs * US_PER_MS
            val endUs = request.endMs * US_PER_MS
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            copyMuxedSamples(extractor, createdMuxer, trackMap, maxBufferSize, startUs, endUs, onProgress)
            onProgress(ClipTrimDefaults.MAX_PROGRESS_PERCENT)
            Result.success(ClipTrimMode.LOSSLESS)
        } catch (e: IOException) {
            e.rethrowIfCancellation()
            Timber.w(e, "Media3ClipTrimmer: lossless IO failure")
            Result.failure(e)
        } catch (e: IllegalStateException) {
            e.rethrowIfCancellation()
            Timber.w(e, "Media3ClipTrimmer: lossless state failure")
            Result.failure(e)
        } catch (e: IllegalArgumentException) {
            e.rethrowIfCancellation()
            Timber.w(e, "Media3ClipTrimmer: lossless arg failure")
            Result.failure(e)
        } finally {
            releaseMuxerSafely(muxer)
            extractor.release()
        }
    }

    private suspend fun copyMuxedSamples(
        extractor: MediaExtractor,
        muxer: MediaMuxer,
        trackMap: Map<Int, Int>,
        bufferSize: Int,
        startUs: Long,
        endUs: Long,
        onProgress: (Int) -> Unit,
    ) {
        val buffer = ByteBuffer.allocate(bufferSize)
        val bufferInfo = MediaCodec.BufferInfo()
        val spanUs = (endUs - startUs).coerceAtLeast(1L)
        var firstWrittenPtsUs = -1L
        var lastReportedPercent = -1
        var reachedEnd = false
        while (!reachedEnd) {
            currentCoroutineContext().ensureActive()
            val sampleTrack = extractor.sampleTrackIndex
            val sampleTimeUs = if (sampleTrack >= 0) extractor.sampleTime else -1L
            val size = if (sampleTrack >= 0 && sampleTimeUs <= endUs) extractor.readSampleData(buffer, 0) else -1
            if (sampleTrack < 0 || sampleTimeUs > endUs || size < 0) {
                reachedEnd = true
            } else {
                val mappedTrack = trackMap[sampleTrack]
                if (mappedTrack != null) {
                    if (firstWrittenPtsUs < 0L) {
                        firstWrittenPtsUs = sampleTimeUs
                    }
                    bufferInfo.offset = 0
                    bufferInfo.size = size
                    bufferInfo.presentationTimeUs = (sampleTimeUs - firstWrittenPtsUs).coerceAtLeast(0L)
                    // Extractor and codec flag sets differ: extractor ENCRYPTED/PARTIAL_FRAME read as
                    // CODEC_CONFIG/END_OF_STREAM to the muxer, so only the sync bit is carried over.
                    bufferInfo.flags = if ((extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                        MediaCodec.BUFFER_FLAG_KEY_FRAME
                    } else {
                        0
                    }
                    muxer.writeSampleData(mappedTrack, buffer, bufferInfo)
                    val pct = (((sampleTimeUs - firstWrittenPtsUs).coerceAtLeast(0L) * PERCENT_SCALE) / spanUs)
                        .toInt()
                        .coerceIn(0, PERCENT_NEAR_DONE)
                    if (pct != lastReportedPercent) {
                        lastReportedPercent = pct
                        onProgress(pct)
                    }
                }
                extractor.advance()
            }
        }
    }

    private suspend fun trimReEncode(
        request: ClipTrimRequest,
        onProgress: (Int) -> Unit,
    ): Result<ClipTrimMode> = suspendCancellableCoroutine { continuation ->
        val mainHandler = Handler(Looper.getMainLooper())
        val progressHolder = ProgressHolder()
        var pollRunnable: Runnable? = null

        fun detach(transformer: Transformer?, listener: Transformer.Listener?) {
            pollRunnable?.let { mainHandler.removeCallbacks(it) }
            if (transformer != null && listener != null) {
                transformer.removeListener(listener)
            }
            if (activeTransformer === transformer) {
                activeTransformer = null
                activeListener = null
            }
        }

        mainHandler.post {
            if (!continuation.isActive) return@post
            val clipping = MediaItem.ClippingConfiguration.Builder()
                .setStartPositionMs(request.startMs)
                .setEndPositionMs(request.endMs)
                .build()
            val mediaItem = MediaItem.Builder()
                .setUri(Uri.fromFile(request.sourceFile))
                .setClippingConfiguration(clipping)
                .build()

            lateinit var transformer: Transformer
            val listener = object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    detach(transformer, this)
                    onProgress(ClipTrimDefaults.MAX_PROGRESS_PERCENT)
                    if (continuation.isActive) continuation.resume(Result.success(ClipTrimMode.RE_ENCODE))
                }

                override fun onError(
                    composition: Composition,
                    exportResult: ExportResult,
                    exportException: ExportException,
                ) {
                    detach(transformer, this)
                    Timber.w(exportException, "Media3ClipTrimmer: Transformer re-encode failed")
                    if (continuation.isActive) continuation.resume(Result.failure(exportException))
                }
            }

            transformer = Transformer.Builder(context.applicationContext)
                .addListener(listener)
                .build()
            activeTransformer = transformer
            activeListener = listener

            val ticker = object : Runnable {
                override fun run() {
                    if (!continuation.isActive || activeTransformer !== transformer) return
                    val state = transformer.getProgress(progressHolder)
                    if (state == Transformer.PROGRESS_STATE_AVAILABLE) {
                        onProgress(progressHolder.progress.coerceIn(0, PERCENT_NEAR_DONE))
                    }
                    mainHandler.postDelayed(this, PROGRESS_POLL_MS)
                }
            }
            pollRunnable = ticker
            continuation.invokeOnCancellation {
                mainHandler.post {
                    detach(transformer, listener)
                    transformer.cancel()
                }
            }
            try {
                transformer.start(mediaItem, request.outputFile.absolutePath)
                mainHandler.postDelayed(ticker, PROGRESS_POLL_MS)
            } catch (e: IllegalStateException) {
                detach(transformer, listener)
                if (continuation.isActive) continuation.resume(Result.failure(e))
            } catch (e: IOException) {
                detach(transformer, listener)
                if (continuation.isActive) continuation.resume(Result.failure(e))
            }
        }
    }

    private fun parseTracks(
        extractor: MediaExtractor,
        trackCount: Int,
        mediaKind: ClipMediaKind,
    ): ParsedTracks {
        var videoMime: String? = null
        var audioMime: String? = null
        var videoTrackIndex = -1
        var maxDurationUs = 0L
        for (i in 0 until trackCount) {
            val format = extractor.getTrackFormat(i)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
            if (format.containsKey(MediaFormat.KEY_DURATION)) {
                maxDurationUs = maxOf(maxDurationUs, format.getLong(MediaFormat.KEY_DURATION))
            }
            if (mime.startsWith(MIME_PREFIX_VIDEO) && videoMime == null && mediaKind == ClipMediaKind.VIDEO) {
                videoMime = mime
                videoTrackIndex = i
            } else if (mime.startsWith(MIME_PREFIX_AUDIO) && audioMime == null) {
                audioMime = mime
            }
        }
        return ParsedTracks(videoMime, audioMime, videoTrackIndex, maxDurationUs / US_PER_MS)
    }

    // MediaMetadataRetriever throws undocumented RuntimeException on corrupt or unsupported files.
    @Suppress("TooGenericExceptionCaught")
    private fun resolveDurationMs(localFile: File, trackDurationMs: Long): Long {
        if (trackDurationMs > 0L) return trackDurationMs
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(localFile.absolutePath)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } catch (e: RuntimeException) {
            Timber.w(e, "Media3ClipTrimmer: metadata duration lookup failed")
            0L
        } finally {
            retriever.release()
        }
    }

    private fun sampleKeyframesMs(extractor: MediaExtractor, videoTrackIndex: Int): List<Long> {
        extractor.selectTrack(videoTrackIndex)
        val keyframes = mutableListOf<Long>()
        var steps = 0
        var reachedEnd = false
        while (steps < MAX_KEYFRAME_SAMPLES && !reachedEnd) {
            val timeUs = extractor.sampleTime
            if (timeUs < 0L) {
                reachedEnd = true
            } else {
                if ((extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                    val ms = timeUs / US_PER_MS
                    if (keyframes.lastOrNull() != ms) {
                        keyframes += ms
                    }
                }
                val nextStart = timeUs + KEYFRAME_PROBE_STEP_US
                extractor.seekTo(nextStart, MediaExtractor.SEEK_TO_NEXT_SYNC)
                reachedEnd = extractor.sampleTime <= timeUs
                steps++
            }
        }
        extractor.unselectTrack(videoTrackIndex)
        return keyframes
    }

    private fun selectTracksForLossless(extractor: MediaExtractor, mediaKind: ClipMediaKind): List<Int> {
        val result = mutableListOf<Int>()
        for (i in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
            val includeVideo = mediaKind == ClipMediaKind.VIDEO && mime in LOSSLESS_VIDEO_MIMES
            val includeAudio = mime in LOSSLESS_AUDIO_MIMES
            if (includeVideo || includeAudio) {
                result += i
            }
        }
        return result
    }

    // MediaMetadataRetriever throws undocumented RuntimeException on corrupt or unsupported files.
    @Suppress("TooGenericExceptionCaught")
    private fun applyOrientationHint(muxer: MediaMuxer, sourceFile: File, mediaKind: ClipMediaKind) {
        if (mediaKind != ClipMediaKind.VIDEO) return
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(sourceFile.absolutePath)
            val rotation = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION,
            )?.toIntOrNull()
            if (rotation != null) {
                muxer.setOrientationHint(rotation)
            }
        } catch (e: RuntimeException) {
            Timber.w(e, "Media3ClipTrimmer: orientation hint skipped")
        } finally {
            retriever.release()
        }
    }

    private fun findFirstTrackIndex(extractor: MediaExtractor, prefix: String): Int {
        for (i in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith(prefix)) return i
        }
        return -1
    }

    private fun normalizeBuckets(buckets: LongArray): FloatArray {
        val maxVal = buckets.maxOrNull()?.coerceAtLeast(1L) ?: 1L
        return FloatArray(buckets.size) { index ->
            val ratio = buckets[index].toFloat() / maxVal.toFloat()
            ratio.coerceIn(MIN_BAR_HEIGHT, 1f)
        }
    }

    private fun releaseMuxerSafely(muxer: MediaMuxer?) {
        if (muxer == null) return
        try {
            muxer.stop()
        } catch (e: IllegalStateException) {
            Timber.d(e, "Media3ClipTrimmer: muxer stop skipped")
        } finally {
            try {
                muxer.release()
            } catch (e: IllegalStateException) {
                Timber.d(e, "Media3ClipTrimmer: muxer release skipped")
            }
        }
    }

    private data class ParsedTracks(
        val videoMime: String?,
        val audioMime: String?,
        val videoTrackIndex: Int,
        val maxDurationMs: Long,
    ) {
        fun supportsLossless(mediaKind: ClipMediaKind): Boolean = when (mediaKind) {
            ClipMediaKind.VIDEO ->
                videoMime in LOSSLESS_VIDEO_MIMES &&
                    (audioMime == null || audioMime in LOSSLESS_AUDIO_MIMES)
            ClipMediaKind.AUDIO -> audioMime in LOSSLESS_AUDIO_MIMES
        }
    }

    private companion object {
        const val VIDEO_EXT = "mp4"
        const val AUDIO_EXT = "m4a"
        const val MIME_PREFIX_VIDEO = "video/"
        const val MIME_PREFIX_AUDIO = "audio/"
        const val US_PER_MS = 1000L
        const val KEYFRAME_PROBE_STEP_US = 500_000L
        const val MAX_KEYFRAME_SAMPLES = 256
        const val DEFAULT_BUFFER_SIZE_BYTES = 1024 * 1024
        const val PROGRESS_POLL_MS = 150L
        const val TRACK_PROBE_TIMEOUT_SEC = 5L
        const val PERCENT_SCALE = 100L
        const val PERCENT_NEAR_DONE = 99
        const val MIN_BAR_HEIGHT = 0.15f
        val LOSSLESS_VIDEO_MIMES = setOf("video/avc", "video/hevc", "video/mp4v-es", "video/3gpp")
        val LOSSLESS_AUDIO_MIMES = setOf("audio/mp4a-latm", "audio/3gpp", "audio/amr-wb")
    }
}
