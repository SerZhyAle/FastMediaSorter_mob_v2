package com.sza.fastmediasorter.data.wear

import com.google.gson.Gson
import com.sza.fastmediasorter.core.capability.CapabilityAvailability
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.domain.model.WearEventEnvelope
import com.sza.fastmediasorter.domain.model.toWire
import com.sza.fastmediasorter.domain.model.tourist.TouristTileConfig
import com.sza.fastmediasorter.domain.repository.TouristTileSyncPublisher
import com.sza.fastmediasorter.domain.repository.WearableDataLayerRepository
import com.sza.fastmediasorter.service.WearDataLayerPaths
import timber.log.Timber
import javax.inject.Inject

/**
 * FMSAND-5668: publishes the phone's Tourist tile config as one Data Item for the paired watch.
 */
class WearTouristTileSyncPublisher @Inject constructor(
    private val gson: Gson,
    private val capabilityAvailability: CapabilityAvailability,
    private val wearableRepository: WearableDataLayerRepository,
) : TouristTileSyncPublisher {

    override val isSupported: Boolean
        get() = capabilityAvailability.isWatchHealthAvailable()

    override suspend fun publish(config: TouristTileConfig) {
        if (!isSupported || !config.syncToWatch) return
        runCatching {
            val now = System.currentTimeMillis()
            val payload = config.toWire(now)
            val envelope = WearEventEnvelope(
                eventType = WearDataLayerPaths.EVENT_TOURIST_TILES,
                sentAt = now,
                data = gson.toJson(payload).toByteArray(Charsets.UTF_8),
            )
            Timber.d("FMSAND-5668: phone publishing tile config hidden=${config.hiddenNames.size}")
            wearableRepository.putEnvelopeDataItem(WearDataLayerPaths.TOURIST_TILES_FROM_PHONE, envelope)
        }.onFailure { e ->
            e.rethrowIfCancellation()
            Timber.w(e, "Tourist tile config not sent to the watch")
        }
    }
}
