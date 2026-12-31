package com.sza.fastmediasorter.core.playback.resilience

import androidx.media3.common.PlaybackException
import com.sza.streams.catalog.StreamAudioFailure
import com.sza.streams.catalog.StreamFailureClass

/**
 * S5508, STREAM-BANK 2.17 item AL: playback surface reported in the redacted failure report.
 */
enum class StreamPlaybackSurface(val wireName: String) {
    FULL_SCREEN("full-screen"),
    INLINE_AUDIO("inline-audio"),
}

/**
 * S5508, STREAM-BANK 2.17 item AL: coarse scheme category only - never a host, path, port,
 * credential, or query string.
 */
enum class StreamTransportCategory(val wireName: String) {
    HTTPS("https"),
    HTTP("http"),
    RTSP("rtsp"),
    UNKNOWN("unknown"),
    ;

    companion object {
        fun fromUrl(url: String?): StreamTransportCategory {
            val normalized = url?.trim()?.lowercase().orEmpty()
            return when {
                normalized.startsWith("https://") -> HTTPS
                normalized.startsWith("http://") -> HTTP
                normalized.startsWith("rtsp://") || normalized.startsWith("rtsps://") -> RTSP
                else -> UNKNOWN
            }
        }
    }
}

/**
 * S5508, STREAM-BANK 2.17 item AL: strictly allowlisted failure code carried into the clipboard report.
 */
enum class StreamFailureCode(val wireName: String) {
    OFFLINE("offline"),
    TIMEOUT("timeout"),
    NETWORK_CONNECTION_FAILED("network_connection_failed"),
    IO_ERROR("io_error"),
    BEHIND_LIVE_WINDOW("behind_live_window"),
    UNTRUSTED_CERTIFICATE("untrusted_certificate"),
    HTTP_4XX("http_4xx"),
    HTTP_429("http_429"),
    HTTP_5XX("http_5xx"),
    BAD_HTTP_STATUS("bad_http_status"),
    MEDIA_FORMAT_ERROR("media_format_error"),
    DECODER_ERROR("decoder_error"),
    REFUSED("refused"),
    UNREACHABLE("unreachable"),
    ;

    companion object {
        private const val HTTP_CLIENT_MIN = 400
        private const val HTTP_CLIENT_MAX = 499
        private const val HTTP_SERVER_MIN = 500
        private const val HTTP_SERVER_MAX = 599
        private const val PARSING_ERROR_MIN = 3000
        private const val PARSING_ERROR_MAX = 3999
        private const val DECODER_ERROR_MIN = 4000
        private const val DECODER_ERROR_MAX = 4999
        private const val IO_ERROR_MIN = PlaybackException.ERROR_CODE_IO_UNSPECIFIED
        private const val IO_ERROR_MAX = StreamFailureClass.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE

        fun fromWireName(value: String?): StreamFailureCode? = entries.firstOrNull { it.wireName == value }

        internal fun fromFailure(failure: StreamAudioFailure): StreamFailureCode = when {
            failure.failureClass == StreamFailureClass.UNTRUSTED_CERTIFICATE -> UNTRUSTED_CERTIFICATE
            failure.errorCode == StreamFailureClass.ERROR_CODE_TIMEOUT ||
                failure.errorCode == StreamFailureClass.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> TIMEOUT
            failure.errorCode == StreamFailureClass.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ->
                NETWORK_CONNECTION_FAILED
            failure.errorCode == StreamFailureClass.ERROR_CODE_IO_BAD_HTTP_STATUS ->
                classifyHttpStatus(failure.httpStatus)
            failure.errorCode == StreamFailureClass.ERROR_CODE_BEHIND_LIVE_WINDOW -> BEHIND_LIVE_WINDOW
            failure.errorCode in IO_ERROR_MIN..IO_ERROR_MAX -> IO_ERROR
            failure.errorCode in PARSING_ERROR_MIN..PARSING_ERROR_MAX -> MEDIA_FORMAT_ERROR
            failure.errorCode in DECODER_ERROR_MIN..DECODER_ERROR_MAX -> DECODER_ERROR
            else -> UNREACHABLE
        }

        fun fromReason(reason: StreamFailureReason?): StreamFailureCode? = when (reason) {
            StreamFailureReason.UNTRUSTED_CERTIFICATE -> UNTRUSTED_CERTIFICATE
            StreamFailureReason.REFUSED -> REFUSED
            StreamFailureReason.UNREACHABLE -> UNREACHABLE
            StreamFailureReason.DECODER -> DECODER_ERROR
            null -> null
        }

        private fun classifyHttpStatus(httpStatus: Int?): StreamFailureCode = when (httpStatus) {
            null -> BAD_HTTP_STATUS
            StreamFailureClass.HTTP_TOO_MANY_REQUESTS -> HTTP_429
            in HTTP_CLIENT_MIN..HTTP_CLIENT_MAX -> HTTP_4XX
            in HTTP_SERVER_MIN..HTTP_SERVER_MAX -> HTTP_5XX
            else -> BAD_HTTP_STATUS
        }
    }
}

/**
 * Combines the user-facing [reason] with the redacted [code] for the failure dialog and report.
 */
data class StreamFailureDetail(
    val reason: StreamFailureReason,
    val code: StreamFailureCode,
)

internal fun StreamAudioFailure.toDetail(): StreamFailureDetail = StreamFailureDetail(
    reason = toReason(),
    code = StreamFailureCode.fromFailure(this),
)

/**
 * S5508, STREAM-BANK 2.17 item AL: redacted report containing ONLY product version, playback surface,
 * transport category, and classified failure code (when present). Never holds a URL, host, credential,
 * query string, token, channel title, or raw exception text.
 */
data class StreamFailureReport(
    val productVersion: String,
    val surface: StreamPlaybackSurface,
    val transport: StreamTransportCategory,
    val failureCode: StreamFailureCode?,
) {
    fun format(): String = buildString {
        append("version: ").append(productVersion).append('\n')
        append("surface: ").append(surface.wireName).append('\n')
        append("transport: ").append(transport.wireName)
        if (failureCode != null) {
            append('\n').append("failure: ").append(failureCode.wireName)
        }
    }

    companion object {
        private const val UNKNOWN_VERSION = "unknown"

        fun build(
            productVersion: String,
            surface: StreamPlaybackSurface,
            url: String?,
            failureCode: StreamFailureCode?,
        ): StreamFailureReport {
            val safeVersion = productVersion.lineSequence().firstOrNull()?.trim().orEmpty()
                .ifBlank { UNKNOWN_VERSION }
            return StreamFailureReport(
                productVersion = safeVersion,
                surface = surface,
                transport = StreamTransportCategory.fromUrl(url),
                failureCode = failureCode,
            )
        }
    }
}
