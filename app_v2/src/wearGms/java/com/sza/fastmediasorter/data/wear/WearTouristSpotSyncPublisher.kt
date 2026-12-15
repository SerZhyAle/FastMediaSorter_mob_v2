package com.sza.fastmediasorter.data.wear

import com.google.gson.Gson
import com.sza.fastmediasorter.core.capability.CapabilityAvailability
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.domain.model.WearEventEnvelope
import com.sza.fastmediasorter.domain.model.WearTouristSpotsPayload
import com.sza.fastmediasorter.domain.model.toWire
import com.sza.fastmediasorter.domain.model.tourist.SavedSpotsSnapshot
import com.sza.fastmediasorter.domain.repository.TouristSpotSyncPublisher
import com.sza.fastmediasorter.domain.repository.WearableDataLayerRepository
import com.sza.fastmediasorter.service.WearDataLayerPaths
import timber.log.Timber
import javax.inject.Inject

/**
 * FMSAND-5665: publishes the phone's saved spots as one Data Item for the watch.
 *
 * A Data Item rather than a message: it waits out a disconnection and the watch merges it on arrival.
 * Only a build offering the watch Tourist sends it - the same capability that gates the watch health
 * tiles - so a build declared without watch location features transfers none.
 */
class WearTouristSpotSyncPublisher @Inject constructor(
    private val gson: Gson,
    private val capabilityAvailability: CapabilityAvailability,
    private val wearableRepository: WearableDataLayerRepository,
) : TouristSpotSyncPublisher {

    override suspend fun publish(snapshot: SavedSpotsSnapshot) {
        if (!capabilityAvailability.isWatchHealthAvailable()) return
        runCatching {
            val now = System.currentTimeMillis()
            val payload = WearTouristSpotsPayload(spots = snapshot.spots.map { it.toWire() }, sentAtMs = now)
            val envelope = WearEventEnvelope(
                eventType = WearDataLayerPaths.EVENT_TOURIST_SPOTS,
                sentAt = now,
                data = gson.toJson(payload).toByteArray(Charsets.UTF_8),
            )
            wearableRepository.putEnvelopeDataItem(WearDataLayerPaths.TOURIST_SPOTS_FROM_PHONE, envelope)
        }.onFailure { e ->
            e.rethrowIfCancellation()
            Timber.w(e, "Tourist saved spots not sent to the watch")
        }
    }
}
