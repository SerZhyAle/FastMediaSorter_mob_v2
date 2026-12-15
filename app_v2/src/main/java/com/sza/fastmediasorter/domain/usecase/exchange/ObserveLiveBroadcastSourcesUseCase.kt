package com.sza.fastmediasorter.domain.usecase.exchange

import com.sza.fastmediasorter.data.broadcast.BroadcastDescriptorDto
import com.sza.fastmediasorter.data.broadcast.BroadcastDescriptorParser
import com.sza.fastmediasorter.data.broadcast.BroadcastEndpointCodec
import com.sza.fastmediasorter.data.broadcast.auth.BroadcastCredentialPair
import com.sza.fastmediasorter.data.local.db.StreamSourceEntity
import com.sza.fastmediasorter.domain.model.ExchangeDeviceBroadcast
import com.sza.fastmediasorter.domain.player.BroadcastPlaybackPairs
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import javax.inject.Inject

/**
 * S4392: Prepares live broadcasts of the exchange account as synthetic [StreamSourceEntity] instances
 * for the "Own" category filter in the streams catalog and for direct one-tap playback from the
 * "Broadcasts of my devices" section. The mapping lives here, not in the UI layer, because it reads
 * the data-layer descriptor parser and builds a Room entity.
 */
class ObserveLiveBroadcastSourcesUseCase @Inject constructor(
    private val observeAccountBroadcasts: ObserveAccountBroadcastsUseCase,
    private val descriptorParser: BroadcastDescriptorParser,
) {

    sealed interface PlaybackPrep {
        data class Ready(val source: StreamSourceEntity) : PlaybackPrep
        data object UnsupportedVersion : PlaybackPrep
        data object Malformed : PlaybackPrep
    }

    /**
     * Emits the current list of live broadcast sources for this account, restarting the shared directory
     * stream whenever [refreshTrigger] emits a non-zero tick.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    operator fun invoke(refreshTrigger: Flow<Long>): Flow<List<StreamSourceEntity>> =
        refreshTrigger.flatMapLatest { tick ->
            if (tick > 0L) observeAccountBroadcasts.refresh()
            observeAccountBroadcasts().map { broadcastGroup ->
                // A record whose box did not open is listed with its reason elsewhere and is never a playable channel.
                broadcastGroup.items.filter { it.sealNotice == null }.mapNotNull { item ->
                    (preparePlayback(item) as? PlaybackPrep.Ready)?.source
                }
            }
        }

    /** Parses [item] into an in-memory playable source and binds its opened credentials without saving to Room. */
    fun preparePlayback(item: ExchangeDeviceBroadcast): PlaybackPrep =
        when (val outcome = descriptorParser.parseDetailed(item.descriptorJson)) {
            is BroadcastDescriptorParser.ParseOutcome.Valid ->
                toSyntheticSource(item, outcome.dto)?.let(PlaybackPrep::Ready) ?: PlaybackPrep.Malformed
            BroadcastDescriptorParser.ParseOutcome.UnsupportedVersion -> PlaybackPrep.UnsupportedVersion
            BroadcastDescriptorParser.ParseOutcome.Malformed -> PlaybackPrep.Malformed
        }

    private fun toSyntheticSource(
        item: ExchangeDeviceBroadcast,
        dto: BroadcastDescriptorDto,
    ): StreamSourceEntity? {
        val primaryUrl = dto.url.trim().takeIf { it.isNotEmpty() } ?: return null
        val id = ID_PREFIX + item.broadcastId
        // Item BF: an own or granted broadcast carries its pair on the opened descriptor in memory only.
        val pair = dto.credentials?.let { BroadcastCredentialPair(it.user, it.password) }
        BroadcastPlaybackPairs.bindForStream(id, pair)
        // S4675: clear on purpose - this row lives in memory only. A broadcast the person keeps is saved through
        // ImportStreamBroadcastUseCase, which seals the keys, and the repository refuses a clear one in any case.
        val endpoints = BroadcastEndpointCodec.encode(dto.endpointsWithTargetLatency())
        val mediaKind = when (item.mode.trim().uppercase()) {
            "AUDIO_ONLY" -> "AUDIO"
            "VIDEO_AUDIO", "VIDEO_ONLY" -> if (primaryUrl.startsWith("rtsp://", ignoreCase = true)) "RTSP" else "VIDEO"
            else -> "VIDEO"
        }
        val displayTitle = item.title?.trim()?.takeIf { it.isNotEmpty() }
            ?: dto.title?.trim()?.takeIf { it.isNotEmpty() }
            ?: item.deviceName?.trim()?.takeIf { it.isNotEmpty() }
            ?: "Broadcast"

        return StreamSourceEntity(
            id = id,
            url = primaryUrl,
            title = displayTitle,
            mediaKind = mediaKind,
            sourceOrigin = SOURCE_ORIGIN_LIVE_BROADCAST,
            sortIndex = Int.MIN_VALUE,
            pinned = false,
            addedAt = System.currentTimeMillis(),
            sourceDeviceId = dto.sourceId,
            broadcastEndpoints = endpoints,
            exchangeEntryId = item.entryKey.takeIf { it.isNotEmpty() },
            exchangeBroadcastId = item.broadcastId,
        )
    }

    companion object {
        const val SOURCE_ORIGIN_LIVE_BROADCAST = "LIVE_BROADCAST"
        const val ID_PREFIX = "live:"

        fun isLiveBroadcast(source: StreamSourceEntity): Boolean =
            source.sourceOrigin == SOURCE_ORIGIN_LIVE_BROADCAST
    }
}
