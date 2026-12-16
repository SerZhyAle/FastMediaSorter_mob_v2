package com.sza.fastmediasorter.wear.data.tourist

import android.content.Context
import android.content.SharedPreferences
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import com.google.gson.annotations.SerializedName
import com.sza.fastmediasorter.wear.domain.tourist.WearElevationSource
import com.sza.fastmediasorter.wear.domain.tourist.WearTouristHike
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * FMSAND-5666: bounded list of recent watch hikes in its own preferences file, excluded from backup.
 *
 * Keeps at most [MAX_HIKES] entries; once the phone has acknowledged an entry, older delivered entries
 * are evicted first so an unacknowledged hike is never dropped while the phone is away.
 */
@Singleton
class PreferencesWearTouristHikeStore @Inject constructor(
    @ApplicationContext private val context: Context,
    private val gson: Gson,
) {

    private val prefs: SharedPreferences by lazy {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    private val mutex = Mutex()

    @Volatile
    private var loaded = false

    private val state = MutableStateFlow<List<WearTouristHike>>(emptyList())
    val hikes: StateFlow<List<WearTouristHike>> = state.asStateFlow()

    suspend fun ensureLoaded() {
        if (loaded) return
        mutex.withLock {
            if (loaded) return
            state.value = withContext(Dispatchers.IO) { readFromDisk() }
            loaded = true
        }
    }

    suspend fun save(hike: WearTouristHike): Result<WearTouristHike> {
        ensureLoaded()
        return mutex.withLock {
            val combined = (listOf(hike) + state.value.filterNot { it.id == hike.id })
                .sortedByDescending { it.endedAtMillis }
            val updated = evictOverflow(combined)
            val committed = withContext(Dispatchers.IO) { persist(updated) }
            if (!committed) {
                Result.failure(IOException("Failed to persist wear tourist hikes"))
            } else {
                state.value = updated
                Result.success(hike)
            }
        }
    }

    suspend fun markDelivered(ids: Set<String>) {
        if (ids.isEmpty()) return
        ensureLoaded()
        mutex.withLock {
            val current = state.value
            if (current.none { it.id in ids && !it.delivered }) return
            val updated = evictOverflow(
                current.map { hike -> if (hike.id in ids) hike.copy(delivered = true) else hike },
            )
            val committed = withContext(Dispatchers.IO) { persist(updated) }
            if (committed) {
                state.value = updated
            }
        }
    }

    suspend fun undelivered(): List<WearTouristHike> {
        ensureLoaded()
        return state.value.filterNot { it.delivered }
    }

    private fun evictOverflow(list: List<WearTouristHike>): List<WearTouristHike> {
        if (list.size <= MAX_HIKES) return list
        val mutable = list.toMutableList()
        while (mutable.size > MAX_HIKES) {
            val oldestDeliveredIndex = mutable.indexOfLast { it.delivered }
            if (oldestDeliveredIndex < 0) break
            mutable.removeAt(oldestDeliveredIndex)
        }
        return mutable
    }

    private fun readFromDisk(): List<WearTouristHike> {
        val raw = prefs.getString(KEY_HIKES, null)
        val array = raw?.takeIf { it.isNotBlank() }?.let(::parseArray)
        return array?.mapNotNull { element -> parseOne(element) }
            ?.distinctBy { it.id }
            ?.sortedByDescending { it.endedAtMillis }
            .orEmpty()
    }

    private fun parseArray(raw: String): JsonArray? = try {
        JsonParser.parseString(raw).takeIf { it.isJsonArray }?.asJsonArray
    } catch (e: JsonParseException) {
        Timber.w(e, "WearTouristHikeStore: stored list unreadable, starting empty")
        null
    }

    private fun parseOne(element: JsonElement): WearTouristHike? = try {
        gson.fromJson(element, WearTouristHikeRecord::class.java)?.toDomain()
    } catch (e: JsonParseException) {
        Timber.w(e, "WearTouristHikeStore: dropping one unreadable hike")
        null
    }

    private fun persist(list: List<WearTouristHike>): Boolean {
        val records: List<WearTouristHikeRecord> = list.map { WearTouristHikeRecord.fromDomain(it) }
        val json = gson.toJson(records)
        return prefs.edit().putString(KEY_HIKES, json).commit()
    }

    private data class WearTouristHikeRecord(
        @SerializedName("id") val id: String?,
        @SerializedName("title") val title: String?,
        @SerializedName("startedAtMillis") val startedAtMillis: Long?,
        @SerializedName("endedAtMillis") val endedAtMillis: Long?,
        @SerializedName("distanceMeters") val distanceMeters: Double?,
        @SerializedName("gainMeters") val gainMeters: Double?,
        @SerializedName("lossMeters") val lossMeters: Double?,
        @SerializedName("movingMillis") val movingMillis: Long?,
        @SerializedName("maxSpeedKmh") val maxSpeedKmh: Float?,
        @SerializedName("elevationSource") val elevationSource: String?,
        @SerializedName("delivered") val delivered: Boolean?,
    ) {
        fun toDomain(): WearTouristHike? = id?.takeIf { it.isNotBlank() }?.let { hikeId ->
            title?.takeIf { it.isNotBlank() }?.let { hikeTitle ->
                startedAtMillis?.let { start ->
                    endedAtMillis?.let { end -> buildDomain(hikeId, hikeTitle, start, end) }
                }
            }
        }

        private fun buildDomain(
            hikeId: String,
            hikeTitle: String,
            start: Long,
            end: Long,
        ): WearTouristHike = WearTouristHike(
            id = hikeId,
            title = hikeTitle,
            startedAtMillis = start,
            endedAtMillis = end,
            distanceMeters = distanceMeters ?: 0.0,
            gainMeters = gainMeters ?: 0.0,
            lossMeters = lossMeters ?: 0.0,
            movingMillis = movingMillis ?: 0L,
            maxSpeedKmh = maxSpeedKmh ?: 0f,
            elevationSource = WearElevationSource.entries.firstOrNull { it.name == elevationSource },
            delivered = delivered == true,
        )

        companion object {
            fun fromDomain(hike: WearTouristHike): WearTouristHikeRecord = WearTouristHikeRecord(
                id = hike.id,
                title = hike.title,
                startedAtMillis = hike.startedAtMillis,
                endedAtMillis = hike.endedAtMillis,
                distanceMeters = hike.distanceMeters,
                gainMeters = hike.gainMeters,
                lossMeters = hike.lossMeters,
                movingMillis = hike.movingMillis,
                maxSpeedKmh = hike.maxSpeedKmh,
                elevationSource = hike.elevationSource?.name,
                delivered = hike.delivered,
            )
        }
    }

    private companion object {
        const val PREFS_NAME = "wear_tourist_hikes"
        const val KEY_HIKES = "hikes"
        const val MAX_HIKES = 10
    }
}
