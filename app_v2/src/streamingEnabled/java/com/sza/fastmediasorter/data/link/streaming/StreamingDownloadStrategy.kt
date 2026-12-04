package com.sza.fastmediasorter.data.link.streaming

import android.content.Context
import com.sza.fastmediasorter.core.log.LinkDownloadTrace
import com.sza.fastmediasorter.domain.model.link.MediaQualityPreference
import com.sza.fastmediasorter.domain.model.link.QualityFallback
import com.sza.fastmediasorter.domain.model.link.StreamingManifest
import com.sza.fastmediasorter.domain.usecase.link.streaming.PipelineOutcome
import com.sza.fastmediasorter.domain.usecase.link.streaming.StreamRefusal
import com.sza.fastmediasorter.domain.usecase.link.streaming.StreamingPipeline
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * S0116 §5.1 pillar I (orchestrator).
 *
 * Real `streamingEnabled/` implementation of [StreamingPipeline]. The flow:
 *
 * 1. DRM pre-flight via [ManifestDrmDetector] - abort early if marker present.
 * 2. Generate session id + ensure cache space via [StreamingCacheCleaner].
 * 3. Download segments through Media3 ([Media3SegmentDownloader]) into the session dir.
 * 4. Remux segments → standard MP4 via [MediaMuxerRemuxer] (sample-copy).
 * 5. Cleanup the session dir on every outcome; only the final MP4, written beside it, survives.
 *
 * Errors are caught and projected to [PipelineOutcome.NetworkError] / [PipelineOutcome.Refused] /
 * [PipelineOutcome.MuxFailed] / [PipelineOutcome.DrmBlocked]. `CancellationException`
 * always propagates so structured concurrency works.
 */
@Singleton
class StreamingDownloadStrategy @Inject constructor(
    @ApplicationContext private val context: Context,
    private val drmDetector: ManifestDrmDetector,
    private val segmentDownloader: Media3SegmentDownloader,
    private val remuxer: MediaMuxerRemuxer,
    private val cacheCleaner: StreamingCacheCleaner,
) : StreamingPipeline {

    override suspend fun fetchAndRemux(
        manifest: StreamingManifest,
        fileName: String,
        quality: MediaQualityPreference,
        accountId: String?,
        onProgress: (downloadedBytes: Long, totalBytes: Long?) -> Unit,
    ): PipelineOutcome {
        val sessionId = cacheCleaner.newSessionId()
        val sessionDir = cacheCleaner.sessionDir(context.cacheDir, sessionId)
        LinkDownloadTrace.tag(
            "streaming-downloader started, manifest=${if (manifest is StreamingManifest.Hls) "hls" else "dash"}, " +
                "target=$fileName session=$sessionId",
        )

        // Written beside the session dir, never inside it, so the dir can go on every outcome while
        // the caller still reads (and later deletes) the MP4.
        val outputFile = java.io.File(sessionDir.parentFile, "$sessionId-$fileName")
        var succeeded = false
        return try {
            val outcome = when {
                // 1. DRM check.
                drmDetector.isDrmProtected(manifest.manifestUrl) -> PipelineOutcome.DrmBlocked

                // 2. Pre-flight cache space: the size is unknown yet, so only the reserve is asked for;
                //    StreamFetchBudget re-checks the free space while the download grows.
                !cacheCleaner.preflightCheck(context.cacheDir, requiredBytes = StreamFetchBudget.RESERVE_BYTES) ->
                    PipelineOutcome.Refused(StreamRefusal.NO_SPACE)

                else -> downloadAndRemux(manifest, quality, accountId, sessionDir, outputFile, onProgress)
            }
            succeeded = outcome is PipelineOutcome.Success
            outcome
        } catch (ce: CancellationException) {
            throw ce
        } catch (refused: StreamRefusedException) {
            LinkDownloadTrace.verbose("streaming refused session=$sessionId outcome=${refused.outcome}")
            refused.outcome
        } catch (t: Throwable) {
            LinkDownloadTrace.verbose(
                "fallback=streaming-network-error session=$sessionId reason=${t::class.simpleName}"
            )
            PipelineOutcome.NetworkError(cause = t)
        } finally {
            // The segment cache has no evictor (NoOpCacheEvictor), so it must go on every outcome.
            runCatching { cacheCleaner.cleanupSession(context.cacheDir, sessionId) }
            if (!succeeded) runCatching { outputFile.delete() }
        }
    }

    private suspend fun downloadAndRemux(
        manifest: StreamingManifest,
        quality: MediaQualityPreference,
        accountId: String?,
        sessionDir: java.io.File,
        outputFile: java.io.File,
        onProgress: (downloadedBytes: Long, totalBytes: Long?) -> Unit,
    ): PipelineOutcome {
        // 3. Segment download.
        val bundle = segmentDownloader.downloadVariant(manifest, quality, sessionDir, accountId, onProgress)

        // 4. Remux.
        LinkDownloadTrace.tag(
            "streaming-downloader remux start, codec=${bundle.videoMime}/${bundle.audioMime}, " +
                "segments=${bundle.segmentFiles.size}",
        )
        return when (val muxed = remuxer.remux(bundle, outputFile)) {
            is RemuxResult.Success -> PipelineOutcome.Success(
                file = muxed.file,
                mime = "video/mp4",
                qualityFallback = QualityFallback.of(quality, muxed.videoShortSidePx),
            )
            is RemuxResult.MuxFailed -> PipelineOutcome.MuxFailed(codec = muxed.codec)
        }
    }
}
