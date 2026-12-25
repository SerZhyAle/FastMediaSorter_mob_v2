package com.sza.fastmediasorter.ui.player.helpers

import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.MediaCodecDecoderException
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import timber.log.Timber

/** Whether a failed playback earns the one software decoder retry of STREAM-BANK 06 §5.3.1. */
@UnstableApi
internal object SoftwareVideoDecoderRetry {

    private const val MAX_CAUSE_DEPTH = 8

    fun isAvailableFor(error: PlaybackException): Boolean {
        val codecInfo = generateSequence(error.cause) { it.cause }
            .take(MAX_CAUSE_DEPTH)
            .filterIsInstance<MediaCodecDecoderException>()
            .firstOrNull()
            ?.codecInfo ?: return false
        return isAvailable(error.errorCode, codecInfo.mimeType, codecInfo.softwareOnly, ::hasSoftwareDecoder)
    }

    fun isAvailable(
        errorCode: Int,
        mimeType: String?,
        failedInSoftware: Boolean,
        hasSoftwareDecoder: (String) -> Boolean,
    ): Boolean = errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED &&
        mimeType != null &&
        MimeTypes.isVideo(mimeType) &&
        !failedInSoftware &&
        hasSoftwareDecoder(mimeType)

    private fun hasSoftwareDecoder(mimeType: String): Boolean = try {
        MediaCodecSelector.PREFER_SOFTWARE.getDecoderInfos(mimeType, false, false)
            .firstOrNull()?.softwareOnly == true
    } catch (e: MediaCodecUtil.DecoderQueryException) {
        Timber.w(e, "Decoder query failed for %s", mimeType)
        false
    }
}
