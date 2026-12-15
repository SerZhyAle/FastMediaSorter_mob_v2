package com.sza.fastmediasorter.wear.domain.repository

// FMSAND-5665: mirror of app_v2 domain/repository/TouristSavedSpotsRepository.kt; change both together.

import com.sza.fastmediasorter.wear.domain.tourist.WearSavedSpot
import com.sza.fastmediasorter.wear.domain.tourist.WearSavedSpotsSnapshot
import kotlinx.coroutines.flow.StateFlow

/**
 * FMSAND-5665: the phone's saved spots and the one the return arrow points at.
 *
 * [snapshot] is the in-memory truth; call [ensureLoaded] once before reading it. Deletions are stored
 * as marked entries ([WearSavedSpot.deleted]) so the watch merge can tell a removal from an absence.
 */
interface WearTouristSavedSpotsRepository {

    val snapshot: StateFlow<WearSavedSpotsSnapshot>

    suspend fun ensureLoaded()

    suspend fun upsert(spot: WearSavedSpot)

    suspend fun replaceSpots(spots: List<WearSavedSpot>)

    suspend fun setActive(id: String?)
}
