package com.sza.fastmediasorter.wear.ui.player.helpers

import com.sza.fastmediasorter.wear.domain.model.WearBroadcastPlayback
import com.sza.fastmediasorter.wear.domain.model.WearBroadcastRoute
import com.sza.fastmediasorter.wear.domain.model.WearNetworkChannel
import com.sza.fastmediasorter.wear.domain.model.WearNetworkChannelKind
import com.sza.fastmediasorter.wear.domain.playback.WearAfterEndAnswer
import com.sza.fastmediasorter.wear.domain.playback.WearStreamFailure
import com.sza.fastmediasorter.wear.domain.usecase.WalkWearBroadcastEndpointsUseCase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

/**
 * S4610: walks a playing broadcast's endpoint list for a player screen (contract LIVE-BROADCAST 12, DEVICE-EXCHANGE
 * 7.7). A failed endpoint moves the player to the next one, and a change of the network kind resolves the broadcast
 * from the top again, so a watch that leaves Wi-Fi reaches the relay and one that comes home is found on the LAN.
 *
 * [reconnectRoute] answers, at the moment the network changes, which broadcast to resolve again - null when nothing
 * is playing that should be reloaded. [onMoved] gets the endpoint to play; [onExhausted] the failure to show when
 * no endpoint after the failed one plays.
 */
class BroadcastEndpointWalkManager(
    private val scope: CoroutineScope,
    private val walkEndpoints: WalkWearBroadcastEndpointsUseCase,
    private val networkChannel: StateFlow<WearNetworkChannel>,
    private val reconnectRoute: () -> WearBroadcastRoute?,
    private val onMoved: suspend (WearBroadcastPlayback.Playable) -> Unit,
    private val onExhausted: (WearStreamFailure) -> Unit,
) {

    private var job: Job? = null

    /**
     * The broadcast whose one after-end reconnect is spent (LIVE-BROADCAST item U). Callers keep `afterPlay` true
     * until the failure screen shows, so without this a producer that answers while its stream cannot play would
     * cycle question - resolve - player error forever. Read and written on the main thread only: every owner's
     * scope runs on Main, and [markPlayed] comes from a player listener.
     */
    private var afterEndSpentFor: String? = null

    init {
        // A link lost on the way is not a change: the kind the watch lands on is compared with the kind it left, so
        // Wi-Fi -> none -> Wi-Fi reloads nothing and Wi-Fi -> none -> LTE resolves again from the top.
        scope.launch {
            networkChannel
                .map { it.kind }
                .filter { it != WearNetworkChannelKind.NONE }
                .distinctUntilChanged()
                .drop(1)
                .collect { kind ->
                    val route = reconnectRoute() ?: return@collect
                    Timber.i("BroadcastEndpointWalkManager: network kind is now %s, resolving from the top", kind)
                    walk(route, fromTop = true, failure = WearStreamFailure.FAILED)
                }
        }
    }

    /**
     * Replaces any walk in flight; the newest failure or reconnect is the one that decides what plays. A walk that
     * followed a broadcast which played ([afterPlay]) and ran out asks the one after-end reconnect (DEVICE-EXCHANGE
     * item DY): a relay `410` or a closed port reaches the player only as an unreached endpoint, so the player error
     * alone cannot tell an ended producer from a lost link.
     */
    fun walk(route: WearBroadcastRoute, fromTop: Boolean, failure: WearStreamFailure, afterPlay: Boolean = false) {
        job?.cancel()
        job = scope.launch {
            val next = walkEndpoints(route, fromTop || awaitLinkReturned())
            when {
                next != null -> onMoved(next)
                afterPlay && afterEndSpentFor != route.record.broadcastId -> askAfterEnd(route, failure)
                else -> {
                    Timber.i("BroadcastEndpointWalkManager: no endpoint after %s plays", route)
                    onExhausted(failure)
                }
            }
        }
    }

    /**
     * S4902: while the watch's own link is down every endpoint and the after-end question fail with it, so a short
     * Wi-Fi drop used to exhaust the walk. A link that returns inside the window is a reconnect, which 7.7 starts
     * from the top; a window that passes with none walks on as before.
     */
    private suspend fun awaitLinkReturned(): Boolean {
        if (networkChannel.value.kind != WearNetworkChannelKind.NONE) return false
        Timber.i("BroadcastEndpointWalkManager: no network, waiting for the link before walking")
        val returned = withTimeoutOrNull(LINK_RETURN_WAIT_MS) {
            networkChannel.first { it.kind != WearNetworkChannelKind.NONE }
        }
        return returned != null
    }

    private suspend fun askAfterEnd(route: WearBroadcastRoute, failure: WearStreamFailure) {
        val answer = walkEndpoints.afterEnd(route.record)
        Timber.d("S4874: wear walk after play ran out, after-end answer=%s", answer)
        Timber.i("BroadcastEndpointWalkManager: walk after play ran out, after-end answer %s", answer)
        when (answer) {
            WearAfterEndAnswer.ENDED -> onExhausted(WearStreamFailure.ENDED)
            // Answered with a status: resolve from the top once more, with no second question.
            WearAfterEndAnswer.ALIVE -> {
                afterEndSpentFor = route.record.broadcastId
                val next = walkEndpoints(route, fromTop = true)
                if (next != null) onMoved(next) else onExhausted(failure)
            }
            WearAfterEndAnswer.NO_ANSWER -> onExhausted(failure)
        }
    }

    /** The broadcast reached `STATE_READY`: the producer proved alive, so a later end earns its own reconnect. */
    fun markPlayed() {
        afterEndSpentFor = null
    }

    fun cancel() {
        job?.cancel()
    }

    private companion object {
        const val LINK_RETURN_WAIT_MS = 15_000L
    }
}
