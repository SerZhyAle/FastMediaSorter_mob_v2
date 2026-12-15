package com.sza.fastmediasorter.wear.data.tourist

import android.content.Context
import com.google.android.gms.wearable.PutDataMapRequest
import com.google.android.gms.wearable.Wearable
import com.google.gson.Gson
import com.sza.fastmediasorter.wear.data.wear.WearDataLayerPaths
import com.sza.fastmediasorter.wear.domain.capability.WearRestrictedCapabilities
import com.sza.fastmediasorter.wear.domain.model.WearEventEnvelope
import com.sza.fastmediasorter.wear.domain.model.WearEventEnvelopeCodec
import com.sza.fastmediasorter.wear.domain.model.WearTouristSpotsPayload
import com.sza.fastmediasorter.wear.domain.model.toWire
import com.sza.fastmediasorter.wear.domain.repository.WearTouristSpotSyncPublisher
import com.sza.fastmediasorter.wear.domain.tourist.WearSavedSpotsSnapshot
import com.sza.fastmediasorter.wear.util.rethrowIfCancellation
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.tasks.await
import timber.log.Timber
import javax.inject.Inject

/**
 * FMSAND-5665: publishes the watch's saved spots as one Data Item for the phone.
 *
 * Not urgent: nobody is waiting on the phone screen for it, and a batched delivery saves the watch
 * battery. The build that withholds Tourist sends nothing, the same guard as the weather request.
 */
class DataLayerWearTouristSpotSyncPublisher @Inject constructor(
    @ApplicationContext private val context: Context,
    private val gson: Gson,
    private val capabilities: WearRestrictedCapabilities,
) : WearTouristSpotSyncPublisher {

    private val envelopeCodec = WearEventEnvelopeCodec()

    override suspend fun publish(snapshot: WearSavedSpotsSnapshot) {
        if (!capabilities.offersHealthFeatures) return
        runCatching {
            val now = System.currentTimeMillis()
            val payload = WearTouristSpotsPayload(spots = snapshot.spots.map { it.toWire() }, sentAtMs = now)
            val envelope = WearEventEnvelope(
                eventType = WearDataLayerPaths.EVENT_TOURIST_SPOTS,
                sentAt = now,
                data = gson.toJson(payload).toByteArray(),
            )
            val request = PutDataMapRequest.create(WearDataLayerPaths.TOURIST_SPOTS_FROM_WATCH).apply {
                dataMap.putByteArray(PAYLOAD_KEY, envelopeCodec.encode(envelope))
            }
            Wearable.getDataClient(context).putDataItem(request.asPutDataRequest()).await()
        }.onFailure { e ->
            e.rethrowIfCancellation()
            Timber.w(e, "Tourist saved spots not sent to the phone")
        }
    }

    private companion object {
        const val PAYLOAD_KEY = "payload"
    }
}
