package com.sza.fastmediasorter.data.tourist

import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.Keep
import com.google.gson.Gson
import com.google.gson.JsonParseException
import com.google.gson.annotations.SerializedName
import com.sza.fastmediasorter.domain.model.tourist.TouristTileConfig
import com.sza.fastmediasorter.domain.repository.TouristTileConfigRepository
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
 * FMSAND-5668: SharedPreferences-backed configuration for Tourist tile visibility and order.
 *
 * Loaded once off the main thread; reads serve the in-memory [StateFlow] with zero disk I/O
 * during live telemetry updates.
 */
@Singleton
class TouristTileConfigRepositoryImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    private val gson: Gson,
) : TouristTileConfigRepository {

    private val prefs: SharedPreferences by lazy {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    private val mutex = Mutex()

    @Volatile
    private var loaded = false

    private val state = MutableStateFlow(TouristTileConfig())

    override val config: StateFlow<TouristTileConfig> = state.asStateFlow()

    override suspend fun ensureLoaded() {
        if (loaded) return
        mutex.withLock {
            if (loaded) return
            state.value = withContext(Dispatchers.IO) { readFromDisk() }
            loaded = true
        }
    }

    override suspend fun update(transform: (TouristTileConfig) -> TouristTileConfig): TouristTileConfig {
        ensureLoaded()
        return mutex.withLock {
            val updated = transform(state.value)
            Timber.d("FMSAND-5668: phone tile config saved hidden=${updated.hiddenNames.size}")
            state.value = updated
            withContext(Dispatchers.IO) { persist(updated) }
            updated
        }
    }

    private fun readFromDisk(): TouristTileConfig {
        val raw = prefs.getString(KEY_CONFIG, null)?.takeIf { it.isNotBlank() } ?: return TouristTileConfig()
        return try {
            gson.fromJson(raw, StoredConfigRecord::class.java)?.let { record ->
                TouristTileConfig(
                    orderedNames = record.orderedNames.orEmpty(),
                    hiddenNames = record.hiddenNames.orEmpty().toSet(),
                    syncToWatch = record.syncToWatch ?: true,
                    updatedAtMillis = record.updatedAtMillis ?: 0L,
                )
            } ?: TouristTileConfig()
        } catch (e: JsonParseException) {
            Timber.w(e, "TouristTileConfig: unreadable config JSON, restoring default")
            TouristTileConfig()
        }
    }

    private fun persist(config: TouristTileConfig) {
        val record = StoredConfigRecord(
            orderedNames = config.orderedNames,
            hiddenNames = config.hiddenNames.toList(),
            syncToWatch = config.syncToWatch,
            updatedAtMillis = config.updatedAtMillis,
        )
        prefs.edit()
            .putString(KEY_CONFIG, gson.toJson(record))
            .apply()
    }

    @Keep
    private data class StoredConfigRecord(
        @SerializedName("orderedNames") val orderedNames: List<String>? = null,
        @SerializedName("hiddenNames") val hiddenNames: List<String>? = null,
        @SerializedName("syncToWatch") val syncToWatch: Boolean? = null,
        @SerializedName("updatedAtMillis") val updatedAtMillis: Long? = null,
    )

    private companion object {
        const val PREFS_NAME = "tourist_tile_config"
        const val KEY_CONFIG = "config_json"
    }
}
