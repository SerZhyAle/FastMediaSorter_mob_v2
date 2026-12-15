package com.sza.fastmediasorter.domain.player

import com.sza.fastmediasorter.data.broadcast.exchange.BroadcastExchangeEndpoints
import java.io.IOException
import java.net.URI

/**
 * Final refusal reasons known by a local broadcast proxy or relay (DEVICE-EXCHANGE 7.6, items CZ, DL, DM, DX).
 * None of these can succeed on immediate automatic retry, so the player stops retrying and surfaces plain words.
 */
enum class BroadcastRefusal {
    /** Viewer limit reached (`503` from relay, `limit-reached` or `capacity` from the server). */
    NO_PLACE_LEFT,

    /** Server or tunnel leaf certificate did not match, or sealed media verification failed (`sealed-failed`). */
    UNTRUSTED_CONNECTION,

    /** Broadcast has ended (`410 Gone`, `404 Not Found`, or tunnel refused as `ended`). */
    ENDED,
}

/** Typed transport exception carrying a [BroadcastRefusal] out of the player's data source without loader retries. */
class BroadcastRefusalException(val refusal: BroadcastRefusal) : IOException("broadcast refused: $refusal")

/**
 * In-memory registry of final broadcast refusals keyed by loopback proxy port, mirroring [BroadcastPlaybackPairs]
 * and [BroadcastPlaybackSessions]. Lets both HTTP and RTSP players learn why a loopback bridge or sealed relay
 * closed a connection without waiting through retry ladders.
 */
object BroadcastLoopbackRefusals {

    private const val MAX_CAUSES = 8
    private const val MAX_PORTS = 16
    private const val LOAD_FACTOR = 0.75f

    private val byPort = object : LinkedHashMap<Int, BroadcastRefusal>(MAX_PORTS, LOAD_FACTOR) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, BroadcastRefusal>): Boolean =
            size > MAX_PORTS
    }

    /** Records that the local proxy on [port] met a final [refusal]. */
    @Synchronized
    fun record(port: Int, refusal: BroadcastRefusal) {
        if (port > 0) {
            byPort.remove(port)
            byPort[port] = refusal
        }
    }

    @Synchronized
    fun forPort(port: Int): BroadcastRefusal? = if (port > 0) byPort[port] else null

    /** Returns the recorded refusal for loopback [url], or null for any non-loopback or clean address. */
    @Synchronized
    fun forUrl(url: String?): BroadcastRefusal? = loopbackPortOf(url)?.let(byPort::get)

    @Synchronized
    fun clear(port: Int) {
        if (port > 0) byPort.remove(port)
    }

    @Synchronized
    fun clearForUrl(url: String?) {
        loopbackPortOf(url)?.let(byPort::remove)
    }

    /** True when [url] targets a local exchange loopback proxy on `127.0.0.1`. */
    fun isLoopbackUrl(url: String?): Boolean = loopbackPortOf(url) != null

    /** Extracts a [BroadcastRefusal] carried in [error]'s cause chain, if any. */
    fun fromError(error: Throwable?): BroadcastRefusal? =
        generateSequence(error) { it.cause }
            .take(MAX_CAUSES)
            .filterIsInstance<BroadcastRefusalException>()
            .firstOrNull()
            ?.refusal

    /** Resolves a final broadcast refusal from [error] first, then from the loopback port of [url]. */
    fun refusalOf(url: String?, error: Throwable?): BroadcastRefusal? = fromError(error) ?: forUrl(url)

    fun isRefusal(error: Throwable?): Boolean = fromError(error) != null

    private fun loopbackPortOf(url: String?): Int? = url
        ?.takeIf { it.isNotBlank() }
        ?.let { runCatching { URI(it) }.getOrNull() }
        ?.takeIf { it.host == BroadcastExchangeEndpoints.LOOPBACK_HOST && it.port > 0 }
        ?.port
}
