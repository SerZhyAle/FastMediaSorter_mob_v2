package com.sza.fastmediasorter.domain.repository

import com.sza.fastmediasorter.domain.model.tourist.SavedSpotsSnapshot

/**
 * FMSAND-5665: hands the phone's saved-spot set to the paired watch.
 *
 * Bound per source set: the companion build sends it when the build offers the watch Tourist, every
 * other build binds a no-op, so no location leaves a build whose store declaration excludes it.
 */
interface TouristSpotSyncPublisher {

    /** Sends the whole set with its deletion marks; the active id stays on this device. */
    suspend fun publish(snapshot: SavedSpotsSnapshot)
}
