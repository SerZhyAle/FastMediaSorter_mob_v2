package com.sza.fastmediasorter.data.tourist

import android.content.Context
import android.content.SharedPreferences
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import com.sza.fastmediasorter.domain.model.tourist.TouristHike
import com.sza.fastmediasorter.domain.repository.TouristHikeRepository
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
 * FMSAND-5666: the Hike Log in its own small preferences file, apart from the trip, the counter and the
 * saved spots, and excluded from backup and device transfer.
 *
 * Read once off the main thread; afterwards [hikes] is served from memory. Each stored element is parsed
 * on its own, so one damaged record costs one hike and not the log. Writes use `commit()` rather than
 * `apply()` because "Save and reset" resets the trip only after the hike is known to be on disk.
 */
@Singleton
class TouristHikeRepositoryImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    private val gson: Gson,
) : TouristHikeRepository {

    private val prefs: SharedPreferences by lazy {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    private val mutex = Mutex()

    @Volatile
    private var loaded = false

    private val state = MutableStateFlow<List<TouristHike>>(emptyList())

    override val hikes: StateFlow<List<TouristHike>> = state.asStateFlow()

    override suspend fun ensureLoaded() {
        if (loaded) return
        mutex.withLock {
            if (loaded) return
            state.value = withContext(Dispatchers.IO) { readFromDisk() }
            loaded = true
        }
    }

    override suspend fun upsert(hike: TouristHike) {
        write { current -> sorted(current.filterNot { it.id == hike.id } + hike) }
    }

    override suspend fun importIfAbsent(hike: TouristHike): Boolean {
        var added = false
        write { current ->
            if (current.any { it.id == hike.id }) {
                current
            } else {
                added = true
                sorted(current + hike)
            }
        }
        return added
    }

    override suspend fun rename(id: String, title: String) {
        write { current -> current.map { if (it.id == id) it.copy(title = title.trim()) else it } }
    }

    override suspend fun delete(id: String) {
        write { current -> current.filterNot { it.id == id } }
    }

    override suspend fun clear() {
        write { emptyList() }
    }

    private suspend fun write(transform: (List<TouristHike>) -> List<TouristHike>) {
        ensureLoaded()
        // Persisting inside the lock keeps the file's write order equal to the memory's, and memory moves
        // only after the disk accepted the list, so a failed write leaves both on the previous log.
        mutex.withLock {
            val updated = transform(state.value)
            if (updated == state.value) return
            withContext(Dispatchers.IO) { persist(updated) }
            state.value = updated
        }
    }

    private fun sorted(list: List<TouristHike>): List<TouristHike> = list.sortedByDescending { it.endedAtMillis }

    private fun readFromDisk(): List<TouristHike> {
        val raw = prefs.getString(KEY_HIKES, null)
        return if (raw.isNullOrBlank()) emptyList() else sorted(parseHikes(raw))
    }

    private fun parseHikes(raw: String): List<TouristHike> {
        val array: JsonArray? = try {
            JsonParser.parseString(raw).takeIf { it.isJsonArray }?.asJsonArray
        } catch (e: JsonParseException) {
            Timber.w(e, "TouristHikeLog: stored list unreadable, starting empty")
            null
        }
        return array?.mapNotNull { element -> parseOne(element) }?.distinctBy { it.id }.orEmpty()
    }

    private fun parseOne(element: JsonElement): TouristHike? = try {
        gson.fromJson(element, TouristHikeRecord::class.java)?.toDomain()
    } catch (e: JsonParseException) {
        Timber.w(e, "TouristHikeLog: dropping one unreadable hike")
        null
    }

    private fun persist(list: List<TouristHike>) {
        val records: List<TouristHikeRecord> = list.map { TouristHikeRecord.fromDomain(it) }
        val json = gson.toJson(records)
        if (!prefs.edit().putString(KEY_HIKES, json).commit()) {
            throw IOException("Hike log not written")
        }
    }

    private companion object {
        const val PREFS_NAME = "tourist_hike_log"
        const val KEY_HIKES = "hikes"
    }
}
