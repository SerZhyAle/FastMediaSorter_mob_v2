package com.sza.fastmediasorter.data.broadcast.exchange

import com.sza.fastmediasorter.data.broadcast.BroadcastEndpointCodec
import com.sza.fastmediasorter.data.broadcast.BroadcastEndpointDto
import com.sza.fastmediasorter.data.security.e2e.E2eBytes
import com.sza.fastmediasorter.data.security.e2e.E2eRelayRecords
import java.net.URI
import java.security.MessageDigest

/**
 * S4160: one way into a live broadcast, read from a stored descriptor endpoint (`LIVE-BROADCAST` 3.2 and
 * `DEVICE-EXCHANGE` 7.7). Only the transports this app plays are modelled; `P2P` and anything unknown are
 * skipped, never an error (strategic 5.3).
 */
sealed interface BroadcastExchangeEndpoint {

    /** Effective latency budget in milliseconds (`LIVE-BROADCAST` 1.7 item V). */
    val targetLatencyMs: Long

    /** A direct LAN endpoint (`HTTP` or `RTSP`), played as it is. */
    data class Lan(
        val url: String,
        override val targetLatencyMs: Long = BroadcastExchangeEndpoints.defaultLanTargetLatencyMs(url),
    ) : BroadcastExchangeEndpoint

    /** The fan-out relay: `https://<publicEndpoint>/v2/b/<broadcastId>/stream`. */
    data class Relay(
        val url: String,
        val server: ExchangeServer,
        val broadcastId: String,
        val certFingerprint: String?,
        /** 27 item DK: the group key of a sealed relay (base64url), played only through the opening proxy. */
        val groupKey: String? = null,
        override val targetLatencyMs: Long = BroadcastExchangeEndpoints.DEFAULT_RELAY_TARGET_LATENCY_MS,
    ) : BroadcastExchangeEndpoint {
        // A group key opens the broadcast: never printed.
        override fun toString(): String = "Relay(server=$server, sealed=${groupKey != null})"
    }

    /** A broadcast tunnel: `fmsx://<publicEndpoint>/b/<broadcastId>/<scheme>`, played as [inner] via a forwarder. */
    data class Tunnel(
        val server: ExchangeServer,
        val broadcastId: String,
        val scheme: String,
        val inner: String,
        val certFingerprint: String?,
        /** 27 item DM: the `SHA256:` pin of the tunnel's own leaf, checked inside the server's TLS; null when clear. */
        val tunnelPin: String? = null,
        override val targetLatencyMs: Long = BroadcastExchangeEndpoints.DEFAULT_TUNNEL_TARGET_LATENCY_MS,
    ) : BroadcastExchangeEndpoint {
        // The pin names the tunnel's certificate and an inner url may carry a LAN address: neither is printed.
        override fun toString(): String = "Tunnel(server=$server, pinned=${tunnelPin != null})"
    }
}

/** An exchange server as a descriptor names it - `host:port` of its `publicEndpoint`. */
data class ExchangeServer(val host: String, val port: Int) {
    val label: String get() = if (port == DEFAULT_TLS_PORT) host else "$host:$port"

    companion object {
        const val DEFAULT_TLS_PORT = 443
    }
}

/** Parsing, ordering and the log-safe forms of the endpoints of a stored channel. */
object BroadcastExchangeEndpoints {

    const val TRANSPORT_HTTP = "HTTP"
    const val TRANSPORT_RTSP = "RTSP"
    const val TRANSPORT_RELAY = "RELAY"
    const val TRANSPORT_TUNNEL = "TUNNEL"
    const val LOOPBACK_HOST = "127.0.0.1"
    const val DEFAULT_RTSP_TARGET_LATENCY_MS = 200L
    const val DEFAULT_HTTP_TARGET_LATENCY_MS = 1_000L
    const val DEFAULT_RELAY_TARGET_LATENCY_MS = 2_000L
    const val DEFAULT_TUNNEL_TARGET_LATENCY_MS = 2_000L

    /** Default target latency for a LAN endpoint omitting `targetLatencyMs` (`LIVE-BROADCAST` 1.7 item V). */
    fun defaultLanTargetLatencyMs(url: String): Long =
        if (url.trim().startsWith("rtsp://", ignoreCase = true)) {
            DEFAULT_RTSP_TARGET_LATENCY_MS
        } else {
            DEFAULT_HTTP_TARGET_LATENCY_MS
        }

    /** LIVE-BROADCAST item J: the host a `TUNNEL.inner` stands on when the producer has no LAN address. */
    const val DOCUMENTATION_HOST = "192.0.2.1"

    /** The inner address of an audio broadcast tunnel before its start (item J, `BroadcastHttpServer.ENDPOINT`). */
    const val PENDING_INNER_AUDIO = "http://$DOCUMENTATION_HOST/live-audio.aac"

    /** The inner address of a video broadcast tunnel before its start: the RTSP server publishes the root path. */
    const val PENDING_INNER_VIDEO = "rtsp://$DOCUMENTATION_HOST/"

    private const val SCHEME_FMSX = "fmsx"
    private const val SCHEME_HTTPS = "https"
    private const val LOOPBACK_SCHEME = "http"
    private const val RELAY_PATH_PREFIX = "/v2/b/"
    private const val RELAY_PATH_SUFFIX = "/stream"
    private const val TUNNEL_PATH_PREFIX = "b"
    private const val TUNNEL_PATH_SEGMENTS = 3
    private const val REDACTED_HEX_CHARS = 8
    private val TUNNEL_SCHEMES = setOf("http", "rtsp")

    /**
     * The endpoints of a channel in the order the producer listed them, which is the order to try (7.7). A row
     * with no stored list is the single endpoint it always was: its [fallbackUrl].
     */
    fun playOrder(stored: String?, fallbackUrl: String): List<BroadcastExchangeEndpoint> =
        if (stored.isNullOrBlank()) {
            listOfNotNull(parseLan(fallbackUrl))
        } else {
            BroadcastEndpointCodec.decode(stored)?.mapNotNull(::parse).orEmpty()
        }

    /**
     * The exchange server a stored channel plays through, for its caption; null for a LAN-only channel. S4675: read
     * from the addresses alone, so a row bound on screen opens no secret, and a row whose key is lost still names it.
     */
    fun exchangeServer(stored: String?): ExchangeServer? = sealedAddresses(stored).firstNotNullOfOrNull {
        when (it) {
            is BroadcastExchangeEndpoint.Relay -> it.server
            is BroadcastExchangeEndpoint.Tunnel -> it.server
            is BroadcastExchangeEndpoint.Lan -> null
        }
    }

    /**
     * S4912: the broadcast id a stored channel plays under, null for a LAN-only channel. The id stands in the
     * address, so it is read like [exchangeServer]: no Keystore call, and a row whose key is lost keeps it.
     */
    fun broadcastId(stored: String?): String? = sealedAddresses(stored).firstNotNullOfOrNull {
        when (it) {
            is BroadcastExchangeEndpoint.Relay -> it.broadcastId
            is BroadcastExchangeEndpoint.Tunnel -> it.broadcastId
            is BroadcastExchangeEndpoint.Lan -> null
        }
    }

    // The sealed exchange endpoints as their addresses alone describe them: no key, so none of these can be played.
    private fun sealedAddresses(stored: String?): Sequence<BroadcastExchangeEndpoint> =
        BroadcastEndpointCodec.decodeMetadata(stored)?.asSequence()
            ?.filter { it.seal?.isKnown == true }
            ?.mapNotNull(::address)
            .orEmpty()

    private fun address(dto: BroadcastEndpointDto): BroadcastExchangeEndpoint? =
        when (dto.transport.trim().uppercase()) {
            TRANSPORT_RELAY -> parseRelay(dto.url.trim(), null)
            TRANSPORT_TUNNEL -> parseTunnel(dto.url.trim(), dto.inner?.trim(), null)
            else -> null
        }

    /**
     * Null for an endpoint this app cannot play: an unknown transport, a `seal` of an unknown version, or a sealed
     * endpoint whose keys never arrived - none is ever played as clear bytes (27 item DK).
     */
    fun parse(dto: BroadcastEndpointDto): BroadcastExchangeEndpoint? {
        val fingerprint = dto.certFingerprint?.trim()?.takeIf { it.isNotEmpty() }
        val seal = dto.seal
        val explicitLatencyMs = dto.targetLatencyMs?.takeIf { it > 0L }
        val groupKey = seal?.key?.takeIf { key ->
            runCatching { E2eBytes.fromB64url(key) }.getOrNull()?.size == E2eRelayRecords.GROUP_KEY_LENGTH
        }
        val tunnelPin = seal?.pin?.trim()?.takeIf { it.isNotEmpty() }
        return when (dto.transport.trim().uppercase()) {
            TRANSPORT_HTTP, TRANSPORT_RTSP ->
                dto.url.trim().takeIf { seal == null }?.let { url -> parseLan(url, explicitLatencyMs) }
            TRANSPORT_RELAY -> parseRelay(dto.url.trim(), fingerprint, explicitLatencyMs)
                ?.takeIf { seal?.isKnown == true && groupKey != null }
                ?.copy(groupKey = groupKey)
            TRANSPORT_TUNNEL -> parseTunnel(dto.url.trim(), dto.inner?.trim(), fingerprint, explicitLatencyMs)
                ?.takeIf { seal?.isKnown == true && tunnelPin != null }
                ?.copy(tunnelPin = tunnelPin)
            else -> null
        }
    }

    /** Exchange addresses cannot be played directly, even when an old row has no endpoint list. */
    fun isExchangeUrl(url: String): Boolean {
        val uri = uriOrNull(url.trim()) ?: return false
        val path = uri.rawPath.orEmpty()
        return uri.scheme.equals(SCHEME_FMSX, ignoreCase = true) ||
            (path.startsWith(RELAY_PATH_PREFIX) && path.endsWith(RELAY_PATH_SUFFIX))
    }

    private fun parseLan(url: String, explicitLatencyMs: Long? = null): BroadcastExchangeEndpoint.Lan? {
        val trimmed = url.trim()
        val uri = uriOrNull(trimmed) ?: return null
        return trimmed.takeIf { uri.scheme?.lowercase() in setOf("http", "https", "rtsp") && !isExchangeUrl(it) }
            ?.let { BroadcastExchangeEndpoint.Lan(it, explicitLatencyMs ?: defaultLanTargetLatencyMs(it)) }
    }

    private fun parseRelay(
        url: String,
        fingerprint: String?,
        explicitLatencyMs: Long? = null,
    ): BroadcastExchangeEndpoint.Relay? {
        val uri = uriOrNull(url)?.takeIf { it.scheme.equals(SCHEME_HTTPS, ignoreCase = true) }
        val server = uri?.let(::serverOf) ?: return null
        val broadcastId = uri.rawPath.orEmpty()
            .takeIf { it.startsWith(RELAY_PATH_PREFIX) && it.endsWith(RELAY_PATH_SUFFIX) }
            ?.removePrefix(RELAY_PATH_PREFIX)?.removeSuffix(RELAY_PATH_SUFFIX)
            ?.takeIf { it.isNotEmpty() && !it.contains('/') }
        return broadcastId?.let {
            BroadcastExchangeEndpoint.Relay(
                url = url,
                server = server,
                broadcastId = it,
                certFingerprint = fingerprint,
                targetLatencyMs = explicitLatencyMs ?: DEFAULT_RELAY_TARGET_LATENCY_MS,
            )
        }
    }

    private fun parseTunnel(
        url: String,
        inner: String?,
        fingerprint: String?,
        explicitLatencyMs: Long? = null,
    ): BroadcastExchangeEndpoint.Tunnel? {
        val uri = uriOrNull(url)?.takeIf { it.scheme.equals(SCHEME_FMSX, ignoreCase = true) }
        val server = uri?.let(::serverOf) ?: return null
        val segments = uri.rawPath.orEmpty().trim('/').split('/')
        // `inner` is never omitted (LIVE-BROADCAST J): without it the path the player needs cannot be rebuilt.
        val valid = segments.size == TUNNEL_PATH_SEGMENTS && segments[0] == TUNNEL_PATH_PREFIX &&
            segments[1].isNotEmpty() && segments[2].lowercase() in TUNNEL_SCHEMES &&
            !inner.isNullOrEmpty() && uriOrNull(inner)?.scheme != null
        return if (valid) {
            BroadcastExchangeEndpoint.Tunnel(
                server = server,
                broadcastId = segments[1],
                scheme = segments[2].lowercase(),
                inner = inner.orEmpty(),
                certFingerprint = fingerprint,
                targetLatencyMs = explicitLatencyMs ?: DEFAULT_TUNNEL_TARGET_LATENCY_MS,
            )
        } else {
            null
        }
    }

    /**
     * [inner] with its host and port replaced by the loopback forwarder's, scheme, path and query kept
     * (`DEVICE-EXCHANGE` 7.7) - the consumer never dials the host of `inner` itself.
     */
    fun rewriteInner(inner: String, forwarderPort: Int): String? =
        uriOrNull(inner)?.takeIf { it.scheme != null }?.let { loopback(it, it.scheme, forwarderPort) }

    /** The relay URL as the player sees it behind the pinning proxy: the same path on the loopback port. */
    fun loopbackRelayUrl(relay: BroadcastExchangeEndpoint.Relay, proxyPort: Int): String? =
        uriOrNull(relay.url)?.let { loopback(it, LOOPBACK_SCHEME, proxyPort) }

    private fun loopback(uri: URI, scheme: String, port: Int): String {
        val query = uri.rawQuery?.let { "?$it" }.orEmpty()
        return "$scheme://$LOOPBACK_HOST:$port${uri.rawPath.orEmpty()}$query"
    }

    /**
     * A `broadcastId` is a capability (`DEVICE-EXCHANGE` 1.2), so a log names it only by the first 8 hex of its
     * SHA-256 (7.9, item AF); neither the id nor a URL carrying it is ever logged.
     */
    fun redact(broadcastId: String): String =
        MessageDigest.getInstance("SHA-256").digest(broadcastId.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(REDACTED_HEX_CHARS)

    private fun serverOf(uri: URI): ExchangeServer? {
        val host = uri.host?.takeIf { it.isNotEmpty() } ?: return null
        val port = uri.port.takeIf { it > 0 } ?: ExchangeServer.DEFAULT_TLS_PORT
        return ExchangeServer(host, port)
    }

    // A stored value that is not a URI is an endpoint this app cannot use, skipped like an unknown transport.
    private fun uriOrNull(value: String): URI? = runCatching { URI(value) }.getOrNull()
}
