package com.sza.fastmediasorter.domain.repository

import com.sza.fastmediasorter.domain.model.tourist.SavedSpot
import com.sza.fastmediasorter.domain.model.tourist.SavedSpotsSnapshot
import kotlinx.coroutines.flow.StateFlow

/**
 * FMSAND-5665: the phone's saved spots and the one the return arrow points at.
 *
 * [snapshot] is the in-memory truth; call [ensureLoaded] once before reading it. Deletions are stored
 * as marked entries ([SavedSpot.deleted]) so the watch merge can tell a removal from an absence.
 */
interface TouristSavedSpotsRepository {

    val snapshot: StateFlow<SavedSpotsSnapshot>

    suspend fun ensureLoaded()

    suspend fun upsert(spot: SavedSpot)

    suspend fun replaceSpots(spots: List<SavedSpot>)

    suspend fun setActive(id: String?)
}
