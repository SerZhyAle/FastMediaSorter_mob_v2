package com.sza.fastmediasorter.domain.usecase.streams

import com.sza.fastmediasorter.data.broadcast.exchange.BroadcastExchangeEndpoints
import com.sza.fastmediasorter.domain.player.BroadcastPlaybackSessions
import com.sza.fastmediasorter.domain.usecase.streams.ResolveBroadcastPlaybackUseCase.Playback
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import javax.inject.Inject

/**
 * Resolves a selected catalog row or active broadcast session at connection time, keeping temporary
 * bridge URLs out of the playlist.
 */
class ResolvePlayerStreamUseCase @Inject constructor(
    private val getSource: GetStreamSourceByUrlUseCase,
    private val resolveBroadcast: ResolveBroadcastPlaybackUseCase,
) {
    suspend operator fun invoke(path: String): Playback {
        // Live tiles and re-launched broadcasts reach the player as bridged loopback URLs registered in
        // BroadcastPlaybackSessions; they are absent from stream_sources by URL.
        val source = (getSource(path) ?: BroadcastPlaybackSessions.forUrl(path)?.source)
            ?.takeIf { it.broadcastEndpoints != null }
            ?: return if (BroadcastExchangeEndpoints.isExchangeUrl(path)) {
                Playback.Unreachable
            } else {
                Playback.Playable(path)
            }
        val playback = resolveBroadcast(source.url, source.broadcastEndpoints, source.id)
        currentCoroutineContext().ensureActive()
        if (playback is Playback.Playable) {
            BroadcastPlaybackSessions.register(playback.url, source, playback.targetLatencyMs)
        }
        return playback
    }
}
