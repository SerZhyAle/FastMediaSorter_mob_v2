package com.sza.fastmediasorter.service

import com.google.gson.Gson
import com.google.gson.JsonParseException
import com.sza.fastmediasorter.core.capability.CapabilityAvailability
import com.sza.fastmediasorter.domain.model.WearEventEnvelopeCodec
import com.sza.fastmediasorter.domain.model.WearTouristSpotsPayload
import com.sza.fastmediasorter.domain.model.toSavedSpotOrNull
import com.sza.fastmediasorter.domain.usecase.tourist.MergeTouristSpotsUseCase
import timber.log.Timber
import javax.inject.Inject

/**
 * FMSAND-5665: merges the watch's saved-spot set into the phone's.
 *
 * A collaborator rather than a branch body in [PhoneWearListenerService], which has no room for another
 * function. A build that does not offer the watch Tourist ignores the item, so the guard on what this
 * build accepts matches the guard on what it sends.
 */
class WearTouristSpotsReceiver @Inject constructor(
    private val gson: Gson,
    private val capabilityAvailability: CapabilityAvailability,
    private val mergeTouristSpotsUseCase: MergeTouristSpotsUseCase,
) {
    private val envelopeCodec = WearEventEnvelopeCodec()

    suspend fun handle(data: ByteArray) {
        if (!capabilityAvailability.isWatchHealthAvailable()) return
        val payload = decode(data) ?: return
        val remote = payload.spots.orEmpty().mapNotNull { it.toSavedSpotOrNull() }
        Timber.d("FMSAND-5665: phone received watch spots count=${remote.size}")
        mergeTouristSpotsUseCase(remote, System.currentTimeMillis())
    }

    private fun decode(data: ByteArray): WearTouristSpotsPayload? = try {
        val envelope = envelopeCodec.decode(data)
        gson.fromJson(envelope.data.decodeToString(), WearTouristSpotsPayload::class.java)
    } catch (e: JsonParseException) {
        Timber.w(e, "Watch Tourist saved spots not decodable - dropped")
        null
    } catch (e: IllegalArgumentException) {
        Timber.w(e, "Watch Tourist saved spots envelope malformed - dropped")
        null
    } catch (e: IllegalStateException) {
        Timber.w(e, "Watch Tourist saved spots envelope is not an object - dropped")
        null
    }
}
