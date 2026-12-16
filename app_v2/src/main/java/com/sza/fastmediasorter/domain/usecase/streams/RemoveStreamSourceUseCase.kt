package com.sza.fastmediasorter.domain.usecase.streams

import com.sza.fastmediasorter.data.broadcast.exchange.BroadcastExchangeEndpoints
import com.sza.fastmediasorter.data.broadcast.exchange.BroadcastLoopbackBridges
import com.sza.fastmediasorter.data.local.db.StreamSourceEntity
import com.sza.fastmediasorter.data.repository.StreamSourceRepository
import com.sza.fastmediasorter.domain.player.BroadcastPlaybackSessions
import com.sza.fastmediasorter.domain.repository.BroadcastPasswordStore
import com.sza.fastmediasorter.domain.usecase.exchange.ObserveLiveBroadcastSourcesUseCase
import java.net.URI
import javax.inject.Inject

class RemoveStreamSourceUseCase @Inject constructor(
    private val repository: StreamSourceRepository,
    private val passwords: BroadcastPasswordStore,
    private val bridges: BroadcastLoopbackBridges,
) {
    /**
     * The password of a protected broadcast lives in the platform secret store beside the row, not in it,
     * so deleting the row alone would leave a secret that no screen can reach and nothing ever clears.
     * Deleting a broadcast channel also closes every local loopback bridge serving it and notifies active
     * playback hosts so no background player or proxy keeps polling the exchange server.
     */
    suspend operator fun invoke(source: StreamSourceEntity) {
        repository.remove(source)
        passwords.remove(source.id)
        val removedUrls = BroadcastPlaybackSessions.removeBySourceId(source.id)
        removedUrls.forEach(::closeLoopbackPortIfLocal)
        broadcastIdOf(source)?.let(bridges::closeByBroadcastId)
    }

    private fun closeLoopbackPortIfLocal(url: String) {
        val uri = runCatching { URI(url) }.getOrNull() ?: return
        if (uri.host == BroadcastExchangeEndpoints.LOOPBACK_HOST && uri.port > 0) {
            bridges.closePort(uri.port)
        }
    }

    private fun broadcastIdOf(source: StreamSourceEntity): String? =
        BroadcastExchangeEndpoints.broadcastId(source.broadcastEndpoints)
            ?: source.id.takeIf { it.startsWith(ObserveLiveBroadcastSourcesUseCase.ID_PREFIX) }
                ?.removePrefix(ObserveLiveBroadcastSourcesUseCase.ID_PREFIX)
                ?.takeIf { it.isNotEmpty() }
}
