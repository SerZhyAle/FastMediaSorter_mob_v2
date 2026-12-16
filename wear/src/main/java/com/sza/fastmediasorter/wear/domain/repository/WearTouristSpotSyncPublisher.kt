package com.sza.fastmediasorter.wear.domain.repository

import com.sza.fastmediasorter.wear.domain.tourist.WearSavedSpotsSnapshot

/** FMSAND-5665: hands the watch's saved-spot set to the paired phone. */
interface WearTouristSpotSyncPublisher {

    /** Sends the whole set with its deletion marks; the active id stays on this device. */
    suspend fun publish(snapshot: WearSavedSpotsSnapshot)
}
