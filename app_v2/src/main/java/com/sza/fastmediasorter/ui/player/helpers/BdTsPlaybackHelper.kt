package com.sza.fastmediasorter.ui.player.helpers

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import com.sza.fastmediasorter.core.util.warnUnlessCancellation
import com.sza.fastmediasorter.data.network.datasource.BdTsStripDataSourceFactory
import com.sza.fastmediasorter.data.network.datasource.TsPacketFormat
import com.sza.fastmediasorter.data.network.datasource.TsPacketFormatDetector
import com.sza.fastmediasorter.utils.SafHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// Only BD_192 requires header stripping; STANDARD_188 and UNKNOWN are plain pass-through.
internal fun shouldUseBdTsStripper(format: TsPacketFormat): Boolean = format == TsPacketFormat.BD_192

internal fun DataSource.Factory.wrapForBdTs(format: TsPacketFormat): DataSource.Factory =
    if (shouldUseBdTsStripper(format)) BdTsStripDataSourceFactory(this) else this

// FLAG_IGNORE_SPLICE_INFO_STREAM prevents ExoPlayer's SpliceInfoDecoder from crashing
// on Blu-ray TS SCTE-35 metadata packets (IllegalStateException in ParsableBitArray.skipBits).
internal fun DataSource.Factory.buildBdTsMediaSourceFactory(format: TsPacketFormat): DefaultMediaSourceFactory {
    val wrapped = wrapForBdTs(format)
    return if (format == TsPacketFormat.BD_192) {
        DefaultMediaSourceFactory(
            wrapped,
            DefaultExtractorsFactory().apply {
                setTsExtractorFlags(DefaultTsPayloadReaderFactory.FLAG_IGNORE_SPLICE_INFO_STREAM)
            }
        )
    } else {
        DefaultMediaSourceFactory(wrapped)
    }
}

// A Blu-ray timestamp that happens to begin with the sync byte probes as UNKNOWN, so a file named as a
// camcorder stream is stripped unless its bytes say plain 188-byte packets.
internal fun localBdTsFormat(name: String, probed: TsPacketFormat): TsPacketFormat = when {
    NetworkPlaybackContainerHint.fromPath(name) != NetworkPlaybackContainerHint.M2TS_TS_CANDIDATE ->
        TsPacketFormat.UNKNOWN
    probed == TsPacketFormat.STANDARD_188 -> probed
    else -> TsPacketFormat.BD_192
}

/**
 * The format a local file or content URI has to be read as; only BD_192 asks for packet stripping.
 * Only an item named as a camcorder stream is opened for the probe. A system-picker URI does not always
 * carry the name, so the provider is asked for it when the URI shows no extension.
 */
internal suspend fun detectLocalBdTsFormat(
    context: Context,
    uri: Uri,
    displayName: String? = null,
): TsPacketFormat {
    val name = displayName?.takeIf { '.' in it } ?: resolveMediaName(context, uri)
    val isCandidate =
        NetworkPlaybackContainerHint.fromPath(name) == NetworkPlaybackContainerHint.M2TS_TS_CANDIDATE
    val probed = if (isCandidate) {
        DefaultDataSource.Factory(context).detectTsFormatSuspend(uri)
    } else {
        TsPacketFormat.UNKNOWN
    }
    return localBdTsFormat(name, probed)
}

private suspend fun resolveMediaName(context: Context, uri: Uri): String {
    val segment = uri.lastPathSegment.orEmpty().substringAfterLast('/')
    if (uri.scheme != ContentResolver.SCHEME_CONTENT || '.' in segment) return segment
    return withContext(Dispatchers.IO) { SafHelper.getDisplayName(context, uri.toString()) } ?: segment
}

/**
 * A source that belongs to one local item. A factory set on the player would also strip, or route
 * through a network data source, every item opened in that player afterwards.
 */
internal fun buildLocalMediaSource(context: Context, item: MediaItem, format: TsPacketFormat): MediaSource =
    DefaultDataSource.Factory(context).buildBdTsMediaSourceFactory(format).createMediaSource(item)

internal suspend fun DataSource.Factory.detectTsFormatSuspend(uri: Uri): TsPacketFormat =
    withContext(Dispatchers.IO) {
        val source = createDataSource()
        try {
            val spec = DataSpec.Builder()
                .setUri(uri)
                .setPosition(0L)
                .setLength(TsPacketFormatDetector.PROBE_BYTES.toLong())
                .build()
            source.open(spec)
            val probe = ByteArray(TsPacketFormatDetector.PROBE_BYTES)
            var totalRead = 0
            while (totalRead < TsPacketFormatDetector.PROBE_BYTES) {
                val n = source.read(probe, totalRead, TsPacketFormatDetector.PROBE_BYTES - totalRead)
                if (n == C.RESULT_END_OF_INPUT) break
                totalRead += n
            }
            TsPacketFormatDetector.detect(probe.copyOf(totalRead))
        } catch (e: Exception) {
            e.warnUnlessCancellation("detectTsFormatSuspend: probe failed for $uri")
            TsPacketFormat.UNKNOWN
        } finally {
            try { source.close() } catch (_: Exception) {}
        }
    }
