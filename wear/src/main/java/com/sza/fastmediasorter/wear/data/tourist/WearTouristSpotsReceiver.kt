package com.sza.fastmediasorter.wear.data.tourist

import com.google.gson.Gson
import com.google.gson.JsonParseException
import com.sza.fastmediasorter.wear.domain.capability.WearRestrictedCapabilities
import com.sza.fastmediasorter.wear.domain.model.WearEventEnvelopeCodec
import com.sza.fastmediasorter.wear.domain.model.WearTouristSpotsPayload
import com.sza.fastmediasorter.wear.domain.model.toWearSavedSpotOrNull
import com.sza.fastmediasorter.wear.domain.usecase.MergeWearTouristSpotsUseCase
import timber.log.Timber
import javax.inject.Inject

/**
 * FMSAND-5665: merges the phone's saved-spot set into the watch's.
 *
 * The build that withholds Tourist ignores the item, so what it accepts matches what it sends.
 */
class WearTouristSpotsReceiver @Inject constructor(
    private val gson: Gson,
    private val capabilities: WearRestrictedCapabilities,
    private val mergeWearTouristSpotsUseCase: MergeWearTouristSpotsUseCase,
) {
    private val envelopeCodec = WearEventEnvelopeCodec()

    suspend fun handle(data: ByteArray) {
        if (!capabilities.offersHealthFeatures) return
        val payload = decode(data) ?: return
        val remote = payload.spots.orEmpty().mapNotNull { it.toWearSavedSpotOrNull() }
        Timber.d("FMSAND-5665: watch received phone spots count=${remote.size}")
        mergeWearTouristSpotsUseCase(remote, System.currentTimeMillis())
    }

    private fun decode(data: ByteArray): WearTouristSpotsPayload? = try {
        val envelope = envelopeCodec.decode(data)
        gson.fromJson(envelope.data.decodeToString(), WearTouristSpotsPayload::class.java)
    } catch (e: JsonParseException) {
        Timber.w(e, "Phone Tourist saved spots not decodable - dropped")
        null
    } catch (e: IllegalArgumentException) {
        Timber.w(e, "Phone Tourist saved spots envelope malformed - dropped")
        null
    } catch (e: IllegalStateException) {
        Timber.w(e, "Phone Tourist saved spots envelope is not an object - dropped")
        null
    }
}
