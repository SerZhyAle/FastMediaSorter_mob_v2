package com.sza.fastmediasorter.wear.domain.usecase

import android.content.Context
import android.net.Uri
import com.google.android.gms.wearable.DataClient
import com.google.android.gms.wearable.DataItem
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.PutDataMapRequest
import com.google.android.gms.wearable.PutDataRequest
import com.google.android.gms.wearable.Wearable
import com.google.gson.Gson
import com.google.gson.JsonParseException
import com.sza.fastmediasorter.wear.data.tourist.PreferencesWearTouristHikeStore
import com.sza.fastmediasorter.wear.data.wear.WearDataLayerPaths
import com.sza.fastmediasorter.wear.domain.capability.WearRestrictedCapabilities
import com.sza.fastmediasorter.wear.domain.model.WearEventEnvelope
import com.sza.fastmediasorter.wear.domain.model.WearEventEnvelopeCodec
import com.sza.fastmediasorter.wear.domain.model.WearTouristHikeAckPayload
import com.sza.fastmediasorter.wear.domain.model.WearTouristHikePayload
import com.sza.fastmediasorter.wear.domain.tourist.WearTouristHike
import com.sza.fastmediasorter.wear.domain.tourist.WearTouristHikeRules
import com.sza.fastmediasorter.wear.domain.tourist.WearTouristTripTracker
import com.sza.fastmediasorter.wear.util.rethrowIfCancellation
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.tasks.await
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * FMSAND-5666: saves the current watch trip before resetting it (ADR-5), publishes each hike as a
 * durable Data Item until the phone acknowledges it (ADR-6), and reconciles pending deliveries.
 */
@Singleton
class SaveWearTouristHikeUseCase @Inject constructor(
    @ApplicationContext private val context: Context,
    private val gson: Gson,
    private val capabilities: WearRestrictedCapabilities,
    private val tripTracker: WearTouristTripTracker,
    private val resetTripUseCase: ResetWearTouristTripUseCase,
    private val hikeStore: PreferencesWearTouristHikeStore,
) {
    private val envelopeCodec = WearEventEnvelopeCodec()

    private val ackUri: Uri = Uri.Builder()
        .scheme(PutDataRequest.WEAR_URI_SCHEME)
        .path(WearDataLayerPaths.TOURIST_HIKE_ACK)
        .build()

    val hikes: StateFlow<List<WearTouristHike>>
        get() = hikeStore.hikes

    suspend fun isTripEmpty(): Boolean = WearTouristHikeRules.isEmpty(tripTracker.current())

    suspend fun saveAndReset(
        defaultTitle: String,
        nowMillis: Long = System.currentTimeMillis(),
    ): Result<WearTouristHike> {
        val snapshot = tripTracker.current()
        val hike = WearTouristHikeRules.fromTrip(snapshot, defaultTitle, nowMillis)
        val saved = hikeStore.save(hike).getOrElse { return Result.failure(it) }
        resetTripUseCase()
        publish(saved)
        reconcile()
        return Result.success(saved)
    }

    suspend fun resetWithoutSaving() {
        resetTripUseCase()
    }

    suspend fun reconcile() {
        hikeStore.ensureLoaded()
        if (!capabilities.offersHealthFeatures) return
        val client = Wearable.getDataClient(context)
        val ackIds = readAckIds(client)
        if (ackIds.isNotEmpty()) {
            hikeStore.markDelivered(ackIds)
            ackIds.forEach { id -> deleteHikeItem(client, id) }
        }
        hikeStore.undelivered().forEach { hike -> publish(hike) }
    }

    private suspend fun publish(hike: WearTouristHike) {
        if (!capabilities.offersHealthFeatures) return
        runCatching {
            val payload: WearTouristHikePayload = hike.toPayload()
            val envelope = WearEventEnvelope(
                eventType = WearDataLayerPaths.EVENT_TOURIST_HIKE,
                sentAt = System.currentTimeMillis(),
                data = gson.toJson(payload).toByteArray(Charsets.UTF_8),
            )
            val request = PutDataMapRequest.create(WearDataLayerPaths.TOURIST_HIKE_PREFIX + hike.id).apply {
                dataMap.putByteArray(PAYLOAD_KEY, envelopeCodec.encode(envelope))
                setUrgent()
            }
            Wearable.getDataClient(context).putDataItem(request.asPutDataRequest()).await()
        }.onFailure { e ->
            e.rethrowIfCancellation()
            Timber.w(e, "Tourist hike not published to the phone")
        }
    }

    private suspend fun readAckIds(client: DataClient): Set<String> = runCatching {
        val buffer = client.getDataItems(ackUri).await()
        try {
            buffer.flatMap { item -> decodeAck(item) }
                .filter { it.isNotBlank() }
                .toSet()
        } finally {
            buffer.release()
        }
    }.onFailure { e ->
        e.rethrowIfCancellation()
        Timber.w(e, "Tourist hike acknowledgement not readable")
    }.getOrDefault(emptySet())

    private fun decodeAck(item: DataItem): List<String> {
        val bytes = item.takeIf { it.uri.path == WearDataLayerPaths.TOURIST_HIKE_ACK }
            ?.let { DataMapItem.fromDataItem(it).dataMap.getByteArray(PAYLOAD_KEY) }
            ?: return emptyList()
        return try {
            val envelope = envelopeCodec.decode(bytes)
            gson.fromJson(envelope.data.decodeToString(), WearTouristHikeAckPayload::class.java)?.ids.orEmpty()
        } catch (e: JsonParseException) {
            Timber.w(e, "Tourist hike acknowledgement not decodable - dropped")
            emptyList()
        } catch (e: IllegalArgumentException) {
            Timber.w(e, "Tourist hike acknowledgement envelope malformed - dropped")
            emptyList()
        } catch (e: IllegalStateException) {
            Timber.w(e, "Tourist hike acknowledgement envelope is not an object - dropped")
            emptyList()
        }
    }

    private suspend fun deleteHikeItem(client: DataClient, id: String) {
        runCatching {
            val uri = Uri.Builder()
                .scheme(PutDataRequest.WEAR_URI_SCHEME)
                .path(WearDataLayerPaths.TOURIST_HIKE_PREFIX + id)
                .build()
            client.deleteDataItems(uri, DataClient.FILTER_LITERAL).await()
        }.onFailure { e ->
            e.rethrowIfCancellation()
            Timber.w(e, "Acknowledged tourist hike DataItem not deleted: %s", id)
        }
    }

    private companion object {
        const val PAYLOAD_KEY = "payload"
    }
}
