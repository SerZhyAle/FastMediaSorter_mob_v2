package com.sza.fastmediasorter.wear.data.tourist

// FMSAND-5665: mirror of app_v2 data/tourist/TouristSavedSpotsRepositoryImpl.kt; change both together.

import android.content.Context
import android.content.SharedPreferences
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import com.sza.fastmediasorter.wear.domain.repository.WearTouristSavedSpotsRepository
import com.sza.fastmediasorter.wear.domain.tourist.WearSavedSpot
import com.sza.fastmediasorter.wear.domain.tourist.WearSavedSpotsSnapshot
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * FMSAND-5665: saved spots in their own small preferences file, apart from the trip and the counter.
 *
 * The file is read once, off the main thread; afterwards [snapshot] is served from memory and every
 * write updates memory first, then persists with `apply()`. Each stored element is parsed on its own,
 * so one damaged record costs one spot and not the list. The file is excluded from backup and device
 * transfer: the coordinates stay on this device.
 */
@Singleton
class PreferencesWearTouristSavedSpotsRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val gson: Gson,
) : WearTouristSavedSpotsRepository {

    private val prefs: SharedPreferences by lazy {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    private val mutex = Mutex()

    @Volatile
    private var loaded = false

    private val state = MutableStateFlow(WearSavedSpotsSnapshot())

    override val snapshot: StateFlow<WearSavedSpotsSnapshot> = state.asStateFlow()

    override suspend fun ensureLoaded() {
        if (loaded) return
        mutex.withLock {
            if (loaded) return
            state.value = withContext(Dispatchers.IO) { readFromDisk() }
            loaded = true
        }
    }

    override suspend fun upsert(spot: WearSavedSpot) = write { current ->
        Timber.d("FMSAND-5665: watch spot upsert deleted=${spot.deleted} live=${current.live.size}")
        val others = current.spots.filterNot { it.id == spot.id }
        current.copy(spots = others + spot)
    }

    override suspend fun replaceSpots(spots: List<WearSavedSpot>) = write { current ->
        val activeStillLive = spots.any { it.id == current.activeId && !it.deleted }
        current.copy(spots = spots, activeId = current.activeId.takeIf { activeStillLive })
    }

    override suspend fun setActive(id: String?) = write { current ->
        if (id == null || current.spots.any { it.id == id && !it.deleted }) current.copy(activeId = id) else current
    }

    private suspend fun write(transform: (WearSavedSpotsSnapshot) -> WearSavedSpotsSnapshot) {
        ensureLoaded()
        // Persisting inside the lock keeps the file's write order equal to the memory's: two writers
        // racing outside it could leave the older list on disk.
        mutex.withLock {
            val updated = transform(state.value)
            state.value = updated
            withContext(Dispatchers.IO) { persist(updated) }
        }
    }

    private fun readFromDisk(): WearSavedSpotsSnapshot {
        val raw = prefs.getString(KEY_SPOTS, null)
        val spots = if (raw.isNullOrBlank()) emptyList() else parseSpots(raw)
        val activeId = prefs.getString(KEY_ACTIVE_ID, null)
            ?.takeIf { id -> spots.any { it.id == id && !it.deleted } }
        return WearSavedSpotsSnapshot(spots = spots, activeId = activeId)
    }

    private fun parseSpots(raw: String): List<WearSavedSpot> {
        val array: JsonArray? = try {
            JsonParser.parseString(raw).takeIf { it.isJsonArray }?.asJsonArray
        } catch (e: JsonParseException) {
            Timber.w(e, "WearTouristSavedSpots: stored list unreadable, starting empty")
            null
        }
        return array?.mapNotNull { element -> parseOne(element) }?.distinctBy { it.id }.orEmpty()
    }

    private fun parseOne(element: JsonElement): WearSavedSpot? = try {
        gson.fromJson(element, WearSavedSpotRecord::class.java)?.toDomain()
    } catch (e: JsonParseException) {
        Timber.w(e, "WearTouristSavedSpots: dropping one unreadable spot")
        null
    }

    private fun persist(snapshot: WearSavedSpotsSnapshot) {
        val json = gson.toJson(snapshot.spots.map { WearSavedSpotRecord.fromDomain(it) })
        prefs.edit()
            .putString(KEY_SPOTS, json)
            .putString(KEY_ACTIVE_ID, snapshot.activeId)
            .apply()
    }

    private companion object {
        const val PREFS_NAME = "wear_tourist_saved_spots"
        const val KEY_SPOTS = "spots"
        const val KEY_ACTIVE_ID = "active_id"
    }
}
