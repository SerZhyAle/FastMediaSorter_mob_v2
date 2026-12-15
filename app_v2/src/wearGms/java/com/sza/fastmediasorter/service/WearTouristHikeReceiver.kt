package com.sza.fastmediasorter.service

import android.content.Context
import android.net.Uri
import com.google.android.gms.wearable.DataClient
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.Wearable
import com.google.gson.Gson
import com.google.gson.JsonParseException
import com.sza.fastmediasorter.core.capability.CapabilityAvailability
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.domain.model.WearEventEnvelope
import com.sza.fastmediasorter.domain.model.WearEventEnvelopeCodec
import com.sza.fastmediasorter.domain.model.WearTouristHikeAckPayload
import com.sza.fastmediasorter.domain.model.WearTouristHikePayload
import com.sza.fastmediasorter.domain.model.toTouristHikeOrNull
import com.sza.fastmediasorter.domain.model.tourist.TouristHikeSource
import com.sza.fastmediasorter.domain.repository.TouristHikeRepository
import com.sza.fastmediasorter.domain.repository.WearableDataLayerRepository
import com.sza.fastmediasorter.domain.tourist.WatchHikeInbox
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.tasks.await
import timber.log.Timber
import javax.inject.Inject

/**
 * FMSAND-5666: imports the hikes the watch saved into the phone's Hike Log and acknowledges them.
 *
 * Each watch hike is its own Data Item, kept by the watch until the acknowledgement lists its id (ADR-6).
 * The import is by id, so a hike that arrives twice - once by the listener, once by [pull] - is added
 * once. A build that does not offer the watch Tourist ignores the items, matching what it sends.
 */
class WearTouristHikeReceiver @Inject constructor(
    @ApplicationContext private val context: Context,
    private val gson: Gson,
    private val capabilityAvailability: CapabilityAvailability,
    private val hikeRepository: TouristHikeRepository,
    private val wearableRepository: WearableDataLayerRepository,
) : WatchHikeInbox {

    private val envelopeCodec = WearEventEnvelopeCodec()

    suspend fun handle(data: ByteArray) {
        if (!capabilityAvailability.isWatchHealthAvailable()) return
        importOne(data)
        acknowledge()
    }

    override suspend fun pull() {
        if (!capabilityAvailability.isWatchHealthAvailable()) return
        val pending = runCatching { readPendingPayloads() }
            .onFailure { e ->
                e.rethrowIfCancellation()
                Timber.w(e, "Watch hikes could not be read from the Data Layer")
            }
            .getOrDefault(emptyList())
        if (pending.isEmpty()) return
        pending.forEach { importOne(it) }
        acknowledge()
    }

    private suspend fun readPendingPayloads(): List<ByteArray> {
        val uri = Uri.parse("wear://*${WearDataLayerPaths.TOURIST_HIKE_PREFIX}")
        val buffer = Wearable.getDataClient(context).getDataItems(uri, DataClient.FILTER_PREFIX).await()
        return try {
            buffer.mapNotNull { DataMapItem.fromDataItem(it).dataMap.getByteArray(PAYLOAD_KEY) }
        } finally {
            buffer.release()
        }
    }

    private suspend fun importOne(data: ByteArray) {
        val hike = decode(data)?.toTouristHikeOrNull()
        if (hike == null) {
            Timber.w("Watch hike without an id or a title - dropped")
            return
        }
        Timber.d("FMSAND-5666: phone imported watch hike id=${hike.id}")
        runCatching { hikeRepository.importIfAbsent(hike) }
            .onFailure { e ->
                e.rethrowIfCancellation()
                Timber.w(e, "Watch hike not written to the Hike Log")
            }
    }

    /** The newest watch ids the log holds; the watch deletes the items it finds listed. */
    private suspend fun acknowledge() {
        runCatching {
            hikeRepository.ensureLoaded()
            val ids = hikeRepository.hikes.value
                .filter { it.source == TouristHikeSource.WATCH }
                .take(ACK_LIMIT)
                .map { it.id }
            val now = System.currentTimeMillis()
            val envelope = WearEventEnvelope(
                eventType = WearDataLayerPaths.EVENT_TOURIST_HIKE_ACK,
                sentAt = now,
                data = gson.toJson(WearTouristHikeAckPayload(ids = ids, sentAtMs = now)).toByteArray(Charsets.UTF_8),
            )
            wearableRepository.putEnvelopeDataItem(WearDataLayerPaths.TOURIST_HIKE_ACK, envelope)
        }.onFailure { e ->
            e.rethrowIfCancellation()
            Timber.w(e, "Watch hike acknowledgement not sent")
        }
    }

    private fun decode(data: ByteArray): WearTouristHikePayload? = try {
        val envelope = envelopeCodec.decode(data)
        gson.fromJson(envelope.data.decodeToString(), WearTouristHikePayload::class.java)
    } catch (e: JsonParseException) {
        Timber.w(e, "Watch hike not decodable - dropped")
        null
    } catch (e: IllegalArgumentException) {
        Timber.w(e, "Watch hike envelope malformed - dropped")
        null
    } catch (e: IllegalStateException) {
        Timber.w(e, "Watch hike envelope is not an object - dropped")
        null
    }

    private companion object {
        const val PAYLOAD_KEY = "payload"
        const val ACK_LIMIT = 50
    }
}
