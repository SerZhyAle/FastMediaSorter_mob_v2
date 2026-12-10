package com.sza.fastmediasorter.ui.player.helpers

import androidx.annotation.StringRes
import androidx.media3.common.PlaybackException
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.streams.StreamAddressSchemes

/**
 * Plain-language categories for permanent media playback errors surfaced in the player overlay.
 */
enum class VideoPlaybackErrorReason {
    DECODER_UNAVAILABLE,
    UNSUPPORTED_FORMAT,
    MALFORMED_OR_CORRUPT,
    GENERIC;

    @StringRes
    fun messageResId(isLocalFile: Boolean): Int {
        if (!isLocalFile) {
            return R.string.player_video_error_network_unsupported
        }
        return when (this) {
            DECODER_UNAVAILABLE -> R.string.player_video_error_decoder
            UNSUPPORTED_FORMAT -> R.string.player_video_error_unsupported
            MALFORMED_OR_CORRUPT -> R.string.player_video_error_corrupt
            GENERIC -> R.string.player_video_error_generic
        }
    }

    companion object {
        private const val MEDIA_CODEC_ERROR_MIN = 4000
        private const val MEDIA_CODEC_ERROR_MAX = 4999
        private const val MEDIA_PLAYER_EXTRA_MALFORMED = -1007
        private const val MEDIA_PLAYER_EXTRA_UNSUPPORTED = -1010

        private val AUDIO_EXTENSIONS = setOf(
            ".mp3", ".flac", ".wav", ".ogg", ".opus", ".aac", ".m4a",
            ".wma", ".ac3", ".eac3", ".wv", ".ape", ".alac", ".mid",
            ".midi", ".amr", ".aiff", ".aif",
        )

        private val REMOTE_PREFIXES = listOf(
            "smb://",
            "sftp://",
            "ftp://",
            "ftps://",
            "rtsp://",
            "gdrive://",
            "onedrive://",
            "dropbox://",
            "cloud://",
        )

        fun fromPlaybackException(error: PlaybackException): VideoPlaybackErrorReason {
            val isUnrecognizedInput = generateSequence<Throwable>(error) { it.cause }
                .any { it.javaClass.simpleName == "UnrecognizedInputFormatException" }
            return classifyPlaybackError(error.errorCode, isUnrecognizedInput)
        }

        internal fun classifyPlaybackError(
            errorCode: Int,
            isUnrecognizedInput: Boolean,
        ): VideoPlaybackErrorReason = when {
            errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED ||
                errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED ||
                isUnrecognizedInput -> MALFORMED_OR_CORRUPT
            errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ||
                errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED ||
                errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED ||
                errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES ->
                UNSUPPORTED_FORMAT
            errorCode in MEDIA_CODEC_ERROR_MIN..MEDIA_CODEC_ERROR_MAX -> DECODER_UNAVAILABLE
            else -> GENERIC
        }

        fun fromMediaPlayerExtra(extra: Int): VideoPlaybackErrorReason = when (extra) {
            MEDIA_PLAYER_EXTRA_UNSUPPORTED -> UNSUPPORTED_FORMAT
            MEDIA_PLAYER_EXTRA_MALFORMED -> MALFORMED_OR_CORRUPT
            else -> GENERIC
        }

        fun isAudioPath(path: String): Boolean {
            val lower = path.lowercase()
            return AUDIO_EXTENSIONS.any { lower.endsWith(it) }
        }

        fun isLocalPlayablePath(path: String): Boolean {
            val lower = path.lowercase()
            return !StreamAddressSchemes.isHttp(lower) &&
                REMOTE_PREFIXES.none { lower.startsWith(it) }
        }
    }
}
