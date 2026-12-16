package com.sza.fastmediasorter.data.wear

import com.sza.fastmediasorter.domain.model.tourist.SavedSpotsSnapshot
import com.sza.fastmediasorter.domain.repository.TouristSpotSyncPublisher
import javax.inject.Inject

/** FMSAND-5665: a build without the Wear companion has no watch to share saved spots with. */
class NoOpTouristSpotSyncPublisher @Inject constructor() : TouristSpotSyncPublisher {

    override suspend fun publish(snapshot: SavedSpotsSnapshot) = Unit
}
