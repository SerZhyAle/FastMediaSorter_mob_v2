package com.sza.fastmediasorter.domain.usecase.tourist

import com.sza.fastmediasorter.core.util.errorUnlessCancellation
import com.sza.fastmediasorter.domain.model.tourist.TouristHike
import com.sza.fastmediasorter.domain.model.tourist.TouristHikeSource
import com.sza.fastmediasorter.domain.model.tourist.TouristTripSnapshot
import com.sza.fastmediasorter.domain.repository.TouristHikeRepository
import com.sza.fastmediasorter.domain.tourist.TouristHikeRules
import com.sza.fastmediasorter.domain.tourist.TouristTripTracker
import javax.inject.Inject
import javax.inject.Singleton

/**
 * FMSAND-5666: "Save and reset" on the phone - the hike is written first and the trip is reset only after
 * the write succeeded (strategic ADR-5). A failed write leaves the trip untouched, and the id derived from
 * the start mark makes a repeated save of the same trip replace its record instead of adding a second.
 */
@Singleton
class SaveTouristHikeUseCase @Inject constructor(
    private val tripTracker: TouristTripTracker,
    private val repository: TouristHikeRepository,
) {

    /** The trip as it stands now, for the confirmation's summary and its empty-trip decision. */
    suspend fun currentTrip(): TouristTripSnapshot = tripTracker.current()

    suspend fun saveAndReset(title: String, nowMillis: Long): Result<TouristHike> {
        val hike = TouristHikeRules.fromTrip(tripTracker.current(), TouristHikeSource.PHONE, title, nowMillis)
        return runCatching { repository.upsert(hike) }
            .onFailure { it.errorUnlessCancellation("TouristHikeLog: hike not saved, trip kept") }
            .map {
                tripTracker.reset()
                hike
            }
    }
}
