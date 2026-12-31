package com.sza.fastmediasorter.ui.player.helpers

import androidx.annotation.StringRes
import androidx.media3.common.ParserException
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
    NETWORK_OR_IO,
    GENERIC;

    @StringRes
    fun messageResId(isLocalFile: Boolean): Int = when {
        this == NETWORK_OR_IO -> R.string.player_video_error_network_io
        this == UNSUPPORTED_FORMAT -> R.string.player_video_error_unsupported
        !isLocalFile && this == MALFORMED_OR_CORRUPT -> R.string.player_video_error_corrupt_remote
        !isLocalFile -> R.string.player_video_error_network_unsupported
        this == DECODER_UNAVAILABLE -> R.string.player_video_error_decoder
        this == MALFORMED_OR_CORRUPT -> R.string.player_video_error_corrupt
        else -> R.string.player_video_error_generic
    }

    companion object {
        private const val IO_ERROR_MIN = 2000
        private const val IO_ERROR_MAX = 2999
        private const val MEDIA_CODEC_ERROR_MIN = 4000
        private const val MEDIA_CODEC_ERROR_MAX = 4999
        private const val MEDIA_PLAYER_EXTRA_MALFORMED = -1007
        private const val MEDIA_PLAYER_EXTRA_UNSUPPORTED = -1010

        private val AUDIO_EXTENSIONS = setOf(
            ".mp3", ".flac", ".ogg", ".opus", ".aac", ".m4a",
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
            val causeChain = generateSequence<Throwable>(error) { it.cause }.toList()
            val isUnrecognizedInput = causeChain.any {
                it.javaClass.simpleName == "UnrecognizedInputFormatException"
            }
            val contentIsMalformed = causeChain.filterIsInstance<ParserException>()
                .firstOrNull()?.contentIsMalformed
            return classifyPlaybackError(error.errorCode, isUnrecognizedInput, contentIsMalformed)
        }

        fun fromThrowable(error: Throwable): VideoPlaybackErrorReason {
            if (error is PlaybackException) return fromPlaybackException(error)
            val isIoError = generateSequence(error) { it.cause }
                .any { it is java.io.IOException }
            return if (isIoError) NETWORK_OR_IO else GENERIC
        }

        internal fun classifyPlaybackError(
            errorCode: Int,
            isUnrecognizedInput: Boolean,
            contentIsMalformed: Boolean? = null,
        ): VideoPlaybackErrorReason {
            val isMalformedCode = errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED ||
                errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED
            return when {
                contentIsMalformed == true -> MALFORMED_OR_CORRUPT
                // UnrecognizedInputFormatException reports contentIsMalformed=false: container is unsupported.
                isUnrecognizedInput -> UNSUPPORTED_FORMAT
                contentIsMalformed == false && isMalformedCode -> UNSUPPORTED_FORMAT
                isMalformedCode -> MALFORMED_OR_CORRUPT
                errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ||
                    errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED ||
                    errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED ||
                    errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES ->
                    UNSUPPORTED_FORMAT
                errorCode in MEDIA_CODEC_ERROR_MIN..MEDIA_CODEC_ERROR_MAX -> DECODER_UNAVAILABLE
                errorCode in IO_ERROR_MIN..IO_ERROR_MAX ||
                    errorCode == PlaybackException.ERROR_CODE_TIMEOUT -> NETWORK_OR_IO
                else -> GENERIC
            }
        }

        fun formatTechnicalDetails(filePath: String, error: PlaybackException): String {
            val fileName = displayNameForDetails(filePath)
            val codeName = PlaybackException.getErrorCodeName(error.errorCode)
            val root = rootCause(error)
            val rootLine = formatCauseLine(root)
            return buildString {
                if (fileName.isNotBlank()) appendLine("File: $fileName")
                appendLine("Code: $codeName (${error.errorCode})")
                append(rootLine)
            }
        }

        fun formatThrowableDetails(filePath: String, error: Throwable): String {
            val fileName = displayNameForDetails(filePath)
            val rootLine = formatCauseLine(rootCause(error))
            return buildString {
                if (fileName.isNotBlank()) appendLine("File: $fileName")
                append(rootLine)
            }
        }

        fun formatMediaPlayerDetails(filePath: String, what: Int, extra: Int): String {
            val fileName = displayNameForDetails(filePath)
            return buildString {
                if (fileName.isNotBlank()) appendLine("File: $fileName")
                append("MediaPlayer what=$what, extra=$extra")
            }
        }

        internal fun displayName(rawPath: String): String = displayNameForDetails(rawPath)

        private fun displayNameForDetails(rawPath: String): String {
            val trimmed = rawPath.trimEnd('/')
            val afterSlash = trimmed.substringAfterLast('/')
            val decoded = afterSlash.substringAfterLast("%2F").substringAfterLast("%2f")
            return decoded.ifBlank { afterSlash }
        }

        private fun rootCause(error: Throwable): Throwable =
            generateSequence(error) { it.cause }.last()

        private fun formatCauseLine(cause: Throwable): String {
            val name = cause.javaClass.simpleName.ifBlank { "Error" }
            val msg = cause.message?.takeIf { it.isNotBlank() }
            return if (msg != null) "Cause: $name: $msg" else "Cause: $name"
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
