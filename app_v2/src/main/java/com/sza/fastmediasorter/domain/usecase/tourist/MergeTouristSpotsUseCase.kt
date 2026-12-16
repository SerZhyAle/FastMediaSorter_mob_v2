package com.sza.fastmediasorter.domain.usecase.tourist

import com.sza.fastmediasorter.domain.model.tourist.SavedSpot
import com.sza.fastmediasorter.domain.model.tourist.SavedSpotsSnapshot
import com.sza.fastmediasorter.domain.repository.TouristSavedSpotsRepository
import com.sza.fastmediasorter.domain.repository.TouristSpotSyncPublisher
import com.sza.fastmediasorter.domain.tourist.SavedSpotMerger
import javax.inject.Inject

/**
 * FMSAND-5665: folds the watch's saved-spot set into the phone's.
 *
 * Writes only when the merge changed the local list, and answers only when the watch lacks something,
 * so two devices that already agree stop exchanging instead of echoing the set back and forth. The
 * arrow's target stays the phone's own choice while that spot is still live.
 */
class MergeTouristSpotsUseCase @Inject constructor(
    private val repository: TouristSavedSpotsRepository,
    private val publisher: TouristSpotSyncPublisher,
) {

    suspend operator fun invoke(remote: List<SavedSpot>, nowMillis: Long) {
        repository.ensureLoaded()
        val local = repository.snapshot.value
        val merged = SavedSpotMerger.merge(local.spots, remote, nowMillis)
        // replaceSpots keeps the active id only while its spot is still live, which is the ADR-7 rule.
        if (!SavedSpotMerger.sameContent(merged, local.spots)) {
            repository.replaceSpots(merged)
        }
        if (!SavedSpotMerger.sameContent(merged, remote)) {
            publisher.publish(SavedSpotsSnapshot(spots = merged))
        }
    }
}
