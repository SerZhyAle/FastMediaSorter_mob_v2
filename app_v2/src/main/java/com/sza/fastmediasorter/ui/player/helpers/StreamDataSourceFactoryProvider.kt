package com.sza.fastmediasorter.ui.player.helpers

import android.content.Context
import android.net.Uri
import android.util.Base64
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import com.sza.fastmediasorter.BuildConfig
import com.sza.fastmediasorter.domain.player.BroadcastLoopbackRefusals
import com.sza.fastmediasorter.domain.player.BroadcastPasswordRequiredException
import com.sza.fastmediasorter.domain.player.BroadcastPlaybackPairs
import com.sza.fastmediasorter.domain.player.BroadcastPlaybackSessions
import com.sza.fastmediasorter.domain.player.BroadcastRefusal
import com.sza.fastmediasorter.domain.player.BroadcastRefusalException
import java.io.IOException
import java.io.OutputStream

/**
 * Builds the streaming HTTP [DataSource.Factory] for internet stream playback.
 *
 * Cross-protocol redirects are mandatory for radio relays because many Icecast/Shoutcast stations
 * 30x-redirect across http<->https.
 *
 * In-band ICY metadata stays requested: ProgressiveMediaPeriod adds `Icy-MetaData: 1` itself and strips the
 * metadata blocks through IcyDataSource when the response headers carry `icy-metaint`. That stripping depends
 * on the wrapper below forwarding [DataSource.getResponseHeaders]; the audible MP3/AAC jumps that once forced
 * `Icy-MetaData: 0` came from the wrapper returning an empty header map, so the blocks reached the decoder.
 */
@UnstableApi
internal object StreamDataSourceFactoryProvider {

    /**
     * @param openSink S2881: when given, every byte read is also copied into the stream it returns.
     * It is asked per address and answers null for anything it is not recording, so the callers that
     * omit it keep the exact source they had - the tee is not merely inert for them, it is not built.
     */
    fun create(context: Context, openSink: ((Uri) -> OutputStream?)? = null): DataSource.Factory {
        val httpFactory = DefaultHttpDataSource.Factory()
            .setUserAgent("FastMediaSorter/${BuildConfig.VERSION_NAME} (Android)")
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(CONNECT_TIMEOUT_MS)
            .setReadTimeoutMs(READ_TIMEOUT_MS)
            .setKeepPostFor302Redirects(false)
        val authAwareFactory = DataSource.Factory {
            val http = RadioHttpDataSource(httpFactory.createDataSource())
            if (openSink == null) http else ListenRecordingTeeDataSource(http, openSink)
        }
        return DefaultDataSource.Factory(context, authAwareFactory)
    }

    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 15_000
}

/**
 * S1015: many IP-camera / DVR HTTP endpoints (mjpg-streamer and similar) are shared as
 * `http://user:pass@host/path` and expect HTTP Basic Auth. [HttpURLConnection] - what
 * [DefaultHttpDataSource] wraps - never reads credentials out of a URI's userinfo the way a
 * browser or curl would, so those streams silently 401 and the manually-added source looks
 * "unreachable" right after being added. This wrapper lifts a present userinfo into an explicit
 * `Authorization: Basic` header and strips it from the URI actually requested.
 */
private class RadioHttpDataSource(
    private val delegate: HttpDataSource,
) : DataSource by delegate {

    override fun open(dataSpec: DataSpec): Long {
        val uri = dataSpec.uri
        val userInfo = uri.userInfo
        val host = uri.host
        val authSpec = if (!userInfo.isNullOrEmpty() && host != null) {
            val authority = if (uri.port != -1) "$host:${uri.port}" else host
            dataSpec.withUri(uri.buildUpon().encodedAuthority(authority).build())
        } else {
            delegate.clearRequestProperty(HEADER_AUTHORIZATION)
            dataSpec
        }
        val effectiveSpec = if (!userInfo.isNullOrEmpty() && host != null) {
            authSpec.withAdditionalHeaders(mapOf(HEADER_AUTHORIZATION to basicAuthHeaderValue(userInfo)))
        } else {
            authSpec
        }
        return try {
            delegate.open(effectiveSpec)
        } catch (e: HttpDataSource.InvalidResponseCodeException) {
            if (e.responseCode == HTTP_UNAUTHORIZED) {
                reopenWithBroadcastPair(effectiveSpec, e)
            } else {
                throw broadcastRefusalOrOriginal(effectiveSpec.uri.toString(), e)
            }
        } catch (e: IOException) {
            val refusal = BroadcastLoopbackRefusals.forUrl(effectiveSpec.uri.toString())
            if (refusal != null) throw BroadcastRefusalException(refusal)
            throw e
        }
    }

    // Kotlin `by` delegation skips Java default methods, so without this the player sees no response headers:
    // no Content-Type hint for the extractor order and no icy-metaint to strip in-band blocks a server sends anyway.
    override fun getResponseHeaders(): Map<String, List<String>> = delegate.responseHeaders

    /**
     * S4258, LIVE-BROADCAST item M: a protected broadcast answers 401 with its challenge, answered once with the
     * pair bound to this address; without a pair, or with one it refuses, the player gets a typed refusal.
     */
    private fun reopenWithBroadcastPair(spec: DataSpec, refusal: HttpDataSource.InvalidResponseCodeException): Long {
        val url = spec.uri.toString()
        // A server may send one challenge per field, in any letter case; the answer reads the fields together.
        val challenge = refusal.headerFields.entries
            .filter { it.key.equals(HEADER_CHALLENGE, ignoreCase = true) }
            .flatMap { it.value }
            .takeIf { it.isNotEmpty() }
            ?.joinToString(", ")
        val pathAndQuery = spec.uri.encodedPath.orEmpty().ifEmpty { "/" } +
            spec.uri.encodedQuery?.let { "?$it" }.orEmpty()
        val answer = BroadcastPlaybackPairs.answerFor(url, challenge, METHOD_GET, pathAndQuery)
        if (answer == null) {
            throw if (BroadcastPlaybackPairs.isProtected(url, challenge)) {
                BroadcastPasswordRequiredException(refused = false)
            } else {
                refusal
            }
        }
        delegate.close()
        return try {
            delegate.open(spec.withAdditionalHeaders(mapOf(HEADER_AUTHORIZATION to answer)))
        } catch (e: HttpDataSource.InvalidResponseCodeException) {
            throw if (e.responseCode == HTTP_UNAUTHORIZED) BroadcastPasswordRequiredException(refused = true) else e
        }
    }

    private fun broadcastRefusalOrOriginal(
        url: String,
        error: HttpDataSource.InvalidResponseCodeException,
    ): IOException {
        val refusal = BroadcastLoopbackRefusals.forUrl(url)
            ?: when {
                BroadcastPlaybackSessions.forUrl(url) == null -> null
                error.responseCode == HTTP_SERVICE_UNAVAILABLE -> BroadcastRefusal.NO_PLACE_LEFT
                error.responseCode == HTTP_GONE -> BroadcastRefusal.ENDED
                else -> null
            }
        return refusal?.let(::BroadcastRefusalException) ?: error
    }

    private fun basicAuthHeaderValue(userInfo: String): String {
        val separatorIndex = userInfo.indexOf(':')
        val user = if (separatorIndex >= 0) userInfo.substring(0, separatorIndex) else userInfo
        val pass = if (separatorIndex >= 0) userInfo.substring(separatorIndex + 1) else ""
        val credentials = "${Uri.decode(user)}:${Uri.decode(pass)}"
        val encoded = Base64.encodeToString(credentials.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        return "Basic $encoded"
    }

    private companion object {
        const val HEADER_AUTHORIZATION = "Authorization"
        const val HTTP_UNAUTHORIZED = 401
        const val HTTP_GONE = 410
        const val HTTP_SERVICE_UNAVAILABLE = 503
        const val HEADER_CHALLENGE = "WWW-Authenticate"
        const val METHOD_GET = "GET"
    }
}
