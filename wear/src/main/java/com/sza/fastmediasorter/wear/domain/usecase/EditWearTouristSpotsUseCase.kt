package com.sza.fastmediasorter.wear.domain.usecase

import com.sza.fastmediasorter.wear.domain.repository.WearTouristSavedSpotsRepository
import com.sza.fastmediasorter.wear.domain.repository.WearTouristSpotSyncPublisher
import javax.inject.Inject

/**
 * FMSAND-5665: delete and select on the watch. There is no rename here: the watch asks for no typing,
 * and a name changed on the phone arrives through the sync. Selecting a spot is not published: the
 * arrow's target is each device's own choice.
 */
class EditWearTouristSpotsUseCase @Inject constructor(
    private val repository: WearTouristSavedSpotsRepository,
    private val publisher: WearTouristSpotSyncPublisher,
) {

    suspend fun delete(id: String, nowMillis: Long) {
        repository.ensureLoaded()
        val snapshot = repository.snapshot.value
        val spot = snapshot.spots.firstOrNull { it.id == id && !it.deleted } ?: return
        repository.upsert(spot.copy(deleted = true, modifiedAtMillis = nowMillis))
        if (snapshot.activeId == id) repository.setActive(null)
        publisher.publish(repository.snapshot.value)
    }

    suspend fun select(id: String?) {
        repository.ensureLoaded()
        repository.setActive(id)
    }
}
