package com.sza.fastmediasorter.domain.repository

import com.sza.fastmediasorter.domain.model.tourist.TouristHike
import kotlinx.coroutines.flow.StateFlow

/**
 * FMSAND-5666: the phone's Hike Log, newest first and without an automatic cap.
 *
 * [hikes] is the in-memory truth; call [ensureLoaded] once before reading it.
 */
interface TouristHikeRepository {

    val hikes: StateFlow<List<TouristHike>>

    suspend fun ensureLoaded()

    /** Replaces a hike with the same id; throws when the store cannot be written. */
    suspend fun upsert(hike: TouristHike)

    /** Adds [hike] only when its id is unknown; true when it was added. */
    suspend fun importIfAbsent(hike: TouristHike): Boolean

    suspend fun rename(id: String, title: String)

    suspend fun delete(id: String)

    suspend fun clear()
}
