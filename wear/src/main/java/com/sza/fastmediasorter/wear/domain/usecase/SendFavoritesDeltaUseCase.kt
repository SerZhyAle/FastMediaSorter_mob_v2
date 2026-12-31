package com.sza.fastmediasorter.wear.domain.usecase

import android.content.Context
import com.google.android.gms.wearable.Wearable
import com.google.gson.Gson
import com.sza.fastmediasorter.wear.data.wear.WearDataLayerPaths
import com.sza.fastmediasorter.wear.domain.model.SOURCE_ID_STREAM
import com.sza.fastmediasorter.wear.domain.model.WearEventEnvelope
import com.sza.fastmediasorter.wear.domain.model.WearEventEnvelopeCodec
import com.sza.fastmediasorter.wear.domain.model.WearFavoritesDeltaPayload
import com.sza.fastmediasorter.wear.domain.repository.WearFavoritesRepository
import com.sza.fastmediasorter.wear.util.rethrowIfCancellation
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.tasks.await
import timber.log.Timber
import javax.inject.Inject

class SendFavoritesDeltaUseCase @Inject constructor(
    private val favoritesRepository: WearFavoritesRepository,
    private val way: WearStreamMarksWayUseCase,
    @ApplicationContext private val context: Context,
    private val gson: Gson
) {

    private val envelopeCodec = WearEventEnvelopeCodec()

    suspend operator fun invoke(): Result<Int> = runCatching {
        val pending = favoritesRepository.getPendingDelta()
        // Rule 28: with an own entry on, the stream stars travel there; file favourites still go to the phone.
        val stars = if (way.isOwnEntryOn()) pending.filter { it.sourceId == SOURCE_ID_STREAM } else emptyList()
        if (stars.isNotEmpty()) favoritesRepository.removeSentDelta(stars)
        val delta = pending - stars.toSet()
        if (delta.isEmpty()) return Result.success(0)

        val payload = WearFavoritesDeltaPayload(items = delta)
        val envelopeBytes = envelopeCodec.encode(
            WearEventEnvelope(
                eventType = WearDataLayerPaths.EVENT_FAVORITES,
                sentAt = System.currentTimeMillis(),
                data = gson.toJson(payload).toByteArray()
            )
        )

        val nodes = Wearable.getNodeClient(context).connectedNodes.await()
        if (nodes.isEmpty()) error("No phone connected")

        for (node in nodes) {
            Wearable.getMessageClient(context)
                .sendMessage(node.id, WearDataLayerPaths.FAVORITES_DELTA, envelopeBytes)
                .await()
        }

        favoritesRepository.removeSentDelta(delta)
        delta.size
    }.onFailure { it.rethrowIfCancellation() }
}
