package com.sza.fastmediasorter.domain.usecase.streams

import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.data.broadcast.auth.BroadcastCredentialPair
import com.sza.fastmediasorter.data.broadcast.exchange.BroadcastEndpointProbe
import com.sza.fastmediasorter.data.broadcast.exchange.BroadcastEndpointProbe.ExchangeAnswer
import com.sza.fastmediasorter.data.broadcast.exchange.BroadcastExchangeEndpoint
import com.sza.fastmediasorter.data.broadcast.exchange.BroadcastExchangeEndpoints
import com.sza.fastmediasorter.data.broadcast.exchange.BroadcastLoopbackBridges
import com.sza.fastmediasorter.data.broadcast.exchange.ExchangeServer
import com.sza.fastmediasorter.data.security.e2e.E2eBytes
import com.sza.fastmediasorter.domain.player.BroadcastPlaybackPairs
import com.sza.fastmediasorter.domain.repository.BroadcastPasswordStore
import com.sza.fastmediasorter.domain.repository.BroadcastPendingStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.IOException
import java.net.URI
import javax.inject.Inject

/**
 * S4160: the URL a player opens for a stream row. A row imported from a descriptor carries its endpoint list,
 * tried in the producer's order - LAN, then `RELAY`, then `TUNNEL` - starting at the top on every call, which is
 * what a reconnect must do (`DEVICE-EXCHANGE` 7.7). An exchange endpoint of any server plays with no entry for
 * it: trust is the endpoint's `certFingerprint`, else the platform chain, and checking is never turned off
 * (item AF, item D). A row without a list plays its `url` exactly as before. A relay that answers `404` (7.6) or
 * `410` (item DX) for the row's broadcast has ended it: the walk stops there and the row reads as ended (item AF),
 * not as a player error.
 */
class ResolveBroadcastPlaybackUseCase @Inject constructor(
    private val probe: BroadcastEndpointProbe,
    private val bridges: BroadcastLoopbackBridges,
    private val passwords: BroadcastPasswordStore,
    private val pendingStore: BroadcastPendingStore,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {

    sealed interface Playback {
        data class Playable(val url: String, val targetLatencyMs: Long? = null) : Playback

        /** A server answered with a certificate neither the descriptor's pin nor the platform accepts. */
        data class TrustRefused(val server: String) : Playback

        /** Nothing in the list answered: the broadcast has ended or is out of reach. */
        data object Unreachable : Playback

        /** S4247: the row came from a link to a broadcast that has not started; it waits until [untilMs]. */
        data class NotStarted(val untilMs: Long) : Playback

        /** S4247: the link of a waiting row passed its `until` before the broadcast started. */
        data object Expired : Playback

        /** S5073: the relay of a waiting row answered `410`: the broadcast ended before the first play. */
        data object Ended : Playback
    }

    /**
     * [url] and [endpoints] are the stored row's `url` and `broadcastEndpoints` columns; [streamId] names the row
     * whose stored broadcast pair the played address answers a protected broadcast's challenge with (item M).
     */
    suspend operator fun invoke(url: String, endpoints: String?, streamId: String? = null): Playback {
        val pair = streamId?.let { passwords.get(it) }
            ?.let { stored -> stored.password?.let { BroadcastCredentialPair(stored.user, it) } }
            ?: streamId?.let(BroadcastPlaybackPairs::forStream)
        if (endpoints == null) {
            return if (BroadcastExchangeEndpoints.isExchangeUrl(url)) {
                Playback.Unreachable
            } else {
                if (pair != null) BroadcastPlaybackPairs.bind(url, pair)
                Playback.Playable(url)
            }
        }
        val waitUntil = streamId?.let { pendingStore.untilMs(it) }
        val now = System.currentTimeMillis()
        val playback = withContext(ioDispatcher) {
            when {
                waitUntil == null -> resolve(url, endpoints, pair)
                waitUntil <= now -> Playback.Unreachable
                else -> resolveWaiting(url, endpoints, pair)
            }
        }
        return if (streamId == null || waitUntil == null) playback else settle(streamId, waitUntil, now, playback)
    }

    /**
     * S4609: closes the loopback bridge a resolved address plays through; an address that is not one of this
     * device's loopback bridges is left alone.
     */
    fun closeBridgeOf(playedUrl: String) {
        val uri = runCatching { URI(playedUrl) }.getOrNull() ?: return
        if (uri.host == BroadcastExchangeEndpoints.LOOPBACK_HOST && uri.port > 0) bridges.closePort(uri.port)
    }

    /** Closes every loopback bridge currently open for [broadcastId]. */
    fun closeBridgesForBroadcast(broadcastId: String) {
        bridges.closeByBroadcastId(broadcastId)
    }

    // S4247: the relay of a broadcast that has not started still passes the TLS probe, so its start is asked of
    // the relay's own answer first. A list with no relay has nothing to ask and walks as before.
    // S5073: a relay `410` is a deliberate end (LIVE-BROADCAST item T), not "not started"; every other status that
    // is not on air, `404` and `503` included, keeps the row waiting.
    private fun resolveWaiting(url: String, endpoints: String, pair: BroadcastCredentialPair?): Playback {
        val relay = BroadcastExchangeEndpoints.playOrder(endpoints, url)
            .filterIsInstance<BroadcastExchangeEndpoint.Relay>()
            .firstOrNull() ?: return resolve(url, endpoints, pair)
        val status = probe.relayStatus(relay)
        return when {
            status == RELAY_GONE -> Playback.Ended
            status in WatchBroadcastStartUseCase.ON_AIR_STATUSES -> resolve(url, endpoints, pair)
            else -> Playback.Unreachable
        }
    }

    /** S4247, LIVE-BROADCAST items S and T: a waiting row ends its wait when it plays, ends or its link expires. */
    private suspend fun settle(streamId: String, waitUntil: Long, now: Long, playback: Playback): Playback = when {
        playback is Playback.Playable || playback == Playback.Ended -> playback.also { pendingStore.clear(streamId) }
        waitUntil <= now -> Playback.Expired.also { pendingStore.clear(streamId) }
        playback == Playback.Unreachable -> Playback.NotStarted(waitUntil)
        else -> playback
    }

    private fun resolve(url: String, endpoints: String, pair: BroadcastCredentialPair?): Playback {
        var refusedBy: String? = null
        for (endpoint in BroadcastExchangeEndpoints.playOrder(endpoints, url)) {
            // The relay checks the pair on its own address, whichever proxy the player reaches it through.
            if (endpoint is BroadcastExchangeEndpoint.Relay) BroadcastPlaybackPairs.bind(endpoint.url, pair)
            val outcome = attempt(endpoint)
            // Item AF: the relay and the tunnel of one list answer for the same broadcast on the same server, so a
            // relay that no longer knows it ends the walk - a tunnel behind it would only fail inside the player.
            if (outcome is Playback.Playable && endpoint.isEndedRelay()) {
                closeBridgeOf(outcome.url)
                break
            }
            when (outcome) {
                is Playback.Playable -> return outcome.also { BroadcastPlaybackPairs.bind(it.url, pair) }
                is Playback.TrustRefused -> refusedBy = refusedBy ?: outcome.server
                // A single endpoint is never "not started" or "expired": those are the row's, decided by settle().
                Playback.Unreachable, is Playback.NotStarted, Playback.Expired, Playback.Ended -> Unit
            }
        }
        return refusedBy?.let(Playback::TrustRefused) ?: Playback.Unreachable
    }

    // The TLS probe of a relay passes for an ended broadcast too; only the relay's own status line says the id is gone
    // (7.6: 404 for an unknown or ended id). Any other answer, silence included, leaves the choice to the player.
    // S4444: DEVICE-EXCHANGE item DX answers `410` for an id whose broadcast ended, which says the same thing.
    private fun BroadcastExchangeEndpoint.isEndedRelay(): Boolean {
        if (this !is BroadcastExchangeEndpoint.Relay) return false
        val status = probe.relayStatus(this)
        return status == RELAY_NOT_FOUND || status == RELAY_GONE
    }

    private fun attempt(endpoint: BroadcastExchangeEndpoint): Playback = when (endpoint) {
        is BroadcastExchangeEndpoint.Lan ->
            if (probe.lanAnswers(endpoint.url)) {
                Playback.Playable(endpoint.url, endpoint.targetLatencyMs)
            } else {
                Playback.Unreachable
            }
        is BroadcastExchangeEndpoint.Relay -> exchange(
            endpoint.server,
            endpoint.certFingerprint,
            endpoint.targetLatencyMs,
        ) {
            relayUrl(endpoint)
        }
        is BroadcastExchangeEndpoint.Tunnel -> exchange(
            endpoint.server,
            endpoint.certFingerprint,
            endpoint.targetLatencyMs,
        ) {
            BroadcastExchangeEndpoints.rewriteInner(endpoint.inner, bridges.tunnelPort(endpoint))
        }
    }

    // A sealed relay is no stream for any player, so it always plays through the opening proxy (27 item DL). A player
    // cannot pin either, so a pinned clear relay plays through the pinning proxy; an unpinned one passed the
    // platform chain just now and the player checks that chain itself.
    private fun relayUrl(endpoint: BroadcastExchangeEndpoint.Relay): String? {
        val groupKey = endpoint.groupKey?.let(E2eBytes::fromB64url)
        return when {
            groupKey != null ->
                BroadcastExchangeEndpoints.loopbackRelayUrl(endpoint, bridges.sealedRelayPort(endpoint, groupKey))
            endpoint.certFingerprint == null -> endpoint.url
            else -> BroadcastExchangeEndpoints.loopbackRelayUrl(endpoint, bridges.relayPort(endpoint))
        }
    }

    private fun exchange(
        server: ExchangeServer,
        pin: String?,
        targetLatencyMs: Long,
        playUrl: () -> String?,
    ): Playback =
        when (probe.exchangeAnswers(server, pin)) {
            ExchangeAnswer.TRUST_REFUSED -> Playback.TrustRefused(server.label)
            ExchangeAnswer.UNREACHABLE -> Playback.Unreachable
            ExchangeAnswer.TRUSTED -> bridged(server.label, targetLatencyMs, playUrl)
        }

    private fun bridged(server: String, targetLatencyMs: Long, playUrl: () -> String?): Playback = try {
        playUrl()?.let { Playback.Playable(it, targetLatencyMs) } ?: Playback.Unreachable
    } catch (e: IOException) {
        Timber.w("ResolveBroadcastPlaybackUseCase: no loopback bridge for %s - %s", server, e.javaClass.simpleName)
        Playback.Unreachable
    }

    companion object {
        private const val RELAY_NOT_FOUND = 404
        private const val RELAY_GONE = 410

        /** The exchange server a stored endpoint list plays through, as `host[:port]`; null for a LAN-only list. */
        fun exchangeServerLabel(endpoints: String?): String? =
            endpoints?.let(BroadcastExchangeEndpoints::exchangeServer)?.label

        /** An exchange address cannot be played directly, even on an old row with no endpoint list. */
        fun isExchangeUrl(url: String): Boolean = BroadcastExchangeEndpoints.isExchangeUrl(url)
    }
}
