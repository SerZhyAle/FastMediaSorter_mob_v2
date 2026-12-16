package com.sza.fastmediasorter.wear.domain.usecase

import com.sza.fastmediasorter.wear.domain.repository.WearTouristSavedSpotsRepository
import com.sza.fastmediasorter.wear.domain.repository.WearTouristSpotSyncPublisher
import com.sza.fastmediasorter.wear.domain.tourist.WearSavedSpot
import com.sza.fastmediasorter.wear.domain.tourist.WearSavedSpotMerger
import com.sza.fastmediasorter.wear.domain.tourist.WearSavedSpotsSnapshot
import javax.inject.Inject

/**
 * FMSAND-5665: folds the phone's saved-spot set into the watch's.
 *
 * Writes only when the merge changed the local list, and answers only when the phone lacks something,
 * so two devices that already agree stop exchanging instead of echoing the set back and forth. The
 * arrow's target stays the watch's own choice while that spot is still live.
 */
class MergeWearTouristSpotsUseCase @Inject constructor(
    private val repository: WearTouristSavedSpotsRepository,
    private val publisher: WearTouristSpotSyncPublisher,
) {

    suspend operator fun invoke(remote: List<WearSavedSpot>, nowMillis: Long) {
        repository.ensureLoaded()
        val local = repository.snapshot.value
        val merged = WearSavedSpotMerger.merge(local.spots, remote, nowMillis)
        // replaceSpots keeps the active id only while its spot is still live, which is the ADR-7 rule.
        if (!WearSavedSpotMerger.sameContent(merged, local.spots)) {
            repository.replaceSpots(merged)
        }
        if (!WearSavedSpotMerger.sameContent(merged, remote)) {
            publisher.publish(WearSavedSpotsSnapshot(spots = merged))
        }
    }
}
