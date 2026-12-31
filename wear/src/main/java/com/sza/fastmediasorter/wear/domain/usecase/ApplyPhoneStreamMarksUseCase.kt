package com.sza.fastmediasorter.wear.domain.usecase

import com.sza.fastmediasorter.wear.data.repository.WearPhonePinsRepository
import com.sza.fastmediasorter.wear.data.repository.WearStreamPinsRepository
import com.sza.fastmediasorter.wear.domain.model.WearStreamPinsPayload
import com.sza.fastmediasorter.wear.domain.model.foldWearStreamIdentity
import com.sza.fastmediasorter.wear.domain.model.toFavoriteRecord
import com.sza.fastmediasorter.wear.domain.repository.WearFavoritesRepository
import com.sza.fastmediasorter.wear.domain.repository.WearStreamChannelRepository
import javax.inject.Inject

/**
 * Takes the phone's pins and stars into this watch. The result came from the phone, so nothing is queued
 * back.
 *
 * A mark is withdrawn only when the phone held it in its previous set and no longer does: a channel the
 * phone does not know never appears there, so a mark made on this watch for it survives.
 */
class ApplyPhoneStreamMarksUseCase @Inject constructor(
    private val phonePinsRepository: WearPhonePinsRepository,
    private val watchPinsRepository: WearStreamPinsRepository,
    private val favoritesRepository: WearFavoritesRepository,
    private val channelRepository: WearStreamChannelRepository,
    private val way: WearStreamMarksWayUseCase
) {

    suspend operator fun invoke(payload: WearStreamPinsPayload) {
        // Ignored by itself, not on the phone's word: an older phone never learns that it should stop.
        if (way.isOwnEntryOn()) return
        val removedPins = phonePinsRepository.observe().value - payload.identities.toSet()
        phonePinsRepository.replaceAll(payload.identities)
        watchPinsRepository.dropPinsRemovedByPhone(removedPins)
        payload.starred?.let { applyStars(it) }
    }

    private suspend fun applyStars(starred: List<String>) {
        val received = starred.toSet()
        val removed = phonePinsRepository.getStars().orEmpty() - received
        val added = if (received.isEmpty()) {
            emptyList()
        } else {
            channelRepository.getAllChannels()
                .filter { foldWearStreamIdentity(it.url) in received }
                .map { it.toFavoriteRecord() }
        }
        favoritesRepository.applyPhoneStreamStars(added, removed)
        // Stored last: an interrupted apply finds the same removals again on the next push.
        phonePinsRepository.replaceStars(starred)
    }
}
