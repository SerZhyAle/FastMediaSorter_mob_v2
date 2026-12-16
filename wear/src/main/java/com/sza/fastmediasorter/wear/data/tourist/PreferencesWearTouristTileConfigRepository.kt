package com.sza.fastmediasorter.wear.data.tourist

import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.Keep
import com.google.gson.Gson
import com.google.gson.JsonParseException
import com.google.gson.annotations.SerializedName
import com.sza.fastmediasorter.wear.domain.model.WearTouristTilesPayload
import com.sza.fastmediasorter.wear.domain.repository.WearTouristTileConfigRepository
import com.sza.fastmediasorter.wear.domain.tourist.WearTouristTileConfig
import com.sza.fastmediasorter.wear.domain.tourist.WearTouristTileMapper
import com.sza.fastmediasorter.wear.domain.tourist.WearTouristTilePreset
import com.sza.fastmediasorter.wear.domain.tourist.WearTouristTileSource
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
 * FMSAND-5668: SharedPreferences-backed configuration for Wear OS Tourist tile visibility and order.
 */
@Singleton
class PreferencesWearTouristTileConfigRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val gson: Gson,
) : WearTouristTileConfigRepository {

    private val prefs: SharedPreferences by lazy {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    private val mutex = Mutex()

    @Volatile
    private var loaded = false

    private val state = MutableStateFlow(WearTouristTileConfig())

    override val config: StateFlow<WearTouristTileConfig> = state.asStateFlow()

    override suspend fun ensureLoaded() {
        if (loaded) return
        mutex.withLock {
            if (loaded) return
            state.value = withContext(Dispatchers.IO) { readFromDisk() }
            loaded = true
        }
    }

    override suspend fun applyPhoneSync(payload: WearTouristTilesPayload) {
        ensureLoaded()
        mutex.withLock {
            val current = state.value
            if (payload.updatedAtMs > 0L && payload.updatedAtMs < current.updatedAtMillis) {
                return@withLock
            }
            val updated = WearTouristTileMapper.fromPhonePayload(
                phoneOrderedNames = payload.orderedNames.orEmpty(),
                phoneHiddenNames = payload.hiddenNames.orEmpty().toSet(),
                updatedAtMillis = if (payload.updatedAtMs > 0L) payload.updatedAtMs else System.currentTimeMillis(),
            )
            state.value = updated
            withContext(Dispatchers.IO) { persist(updated) }
        }
    }

    override suspend fun setPreset(preset: WearTouristTilePreset) {
        ensureLoaded()
        mutex.withLock {
            val updated = WearTouristTileMapper.fromWatchPreset(preset, System.currentTimeMillis())
            Timber.d("FMSAND-5668: watch standalone preset set to $preset")
            state.value = updated
            withContext(Dispatchers.IO) { persist(updated) }
        }
    }

    private fun readFromDisk(): WearTouristTileConfig {
        val raw = prefs.getString(KEY_CONFIG, null)?.takeIf { it.isNotBlank() }
            ?: return WearTouristTileConfig()
        return try {
            gson.fromJson(raw, StoredConfigRecord::class.java)?.let { record ->
                WearTouristTileConfig(
                    orderedNames = record.orderedNames.orEmpty(),
                    hiddenNames = record.hiddenNames.orEmpty().toSet(),
                    source = enumOrDefault(record.source, WearTouristTileSource.DEFAULT),
                    activePreset = enumOrDefault(record.activePreset, WearTouristTilePreset.ALL_TILES),
                    updatedAtMillis = record.updatedAtMillis ?: 0L,
                )
            } ?: WearTouristTileConfig()
        } catch (e: JsonParseException) {
            Timber.w(e, "WearTouristTileConfig: unreadable config JSON, restoring default")
            WearTouristTileConfig()
        }
    }

    private fun persist(config: WearTouristTileConfig) {
        val record = StoredConfigRecord(
            orderedNames = config.orderedNames,
            hiddenNames = config.hiddenNames.toList(),
            source = config.source.name,
            activePreset = config.activePreset.name,
            updatedAtMillis = config.updatedAtMillis,
        )
        prefs.edit()
            .putString(KEY_CONFIG, gson.toJson(record))
            .apply()
    }

    private inline fun <reified T : Enum<T>> enumOrDefault(name: String?, fallback: T): T =
        enumValues<T>().firstOrNull { it.name == name } ?: fallback

    @Keep
    private data class StoredConfigRecord(
        @SerializedName("orderedNames") val orderedNames: List<String>? = null,
        @SerializedName("hiddenNames") val hiddenNames: List<String>? = null,
        @SerializedName("source") val source: String? = null,
        @SerializedName("activePreset") val activePreset: String? = null,
        @SerializedName("updatedAtMillis") val updatedAtMillis: Long? = null,
    )

    private companion object {
        const val PREFS_NAME = "wear_tourist_tile_config"
        const val KEY_CONFIG = "config_json"
    }
}
