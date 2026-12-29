package com.sza.fastmediasorter.data.repository.settings

import android.content.Context
import android.content.SharedPreferences
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import com.sza.core.exchange.offered.OfferedEntry
import com.sza.core.exchange.offered.OfferedState
import com.sza.core.exchange.offered.OfferedStateStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Local-only persistence for the P10a offered-storages list (`REMOTE-CONTROL` 0.29 rules 32-33, P10a/P11).
 *
 * Stored in its own [SharedPreferences] file (`offered_storage_state_v1.xml`), excluded from Android cloud
 * backup, device-to-device transfer (`backup_rules.xml`, `data_extraction_rules.xml`), settings export, and
 * remote settings sync: the offered list belongs solely to this device and is never changed remotely.
 */
@Singleton
class OfferedStorageStateStore internal constructor(
    private val preferences: SharedPreferences,
) : OfferedStateStore {

    @Inject
    constructor(
        @ApplicationContext context: Context,
    ) : this(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE))

    private val lock = Any()
    private val mutableState = MutableStateFlow(readStateLocked())
    private val mutableVersion = MutableStateFlow(0L)

    val stateFlow: StateFlow<OfferedState> = mutableState.asStateFlow()
    val version: StateFlow<Long> = mutableVersion.asStateFlow()

    override fun load(): OfferedState = synchronized(lock) {
        readStateLocked()
    }

    override fun save(state: OfferedState) {
        synchronized(lock) {
            val preLinkSeeded = preferences.getBoolean(KEY_PRELINK_SEEDED, false)
            writeLocked(state, preLinkSeeded)
        }
    }

    /** True once any state (including pre-link seeding or user edits) has been persisted on this device. */
    fun hasPersistedState(): Boolean = synchronized(lock) {
        preferences.contains(KEY_STATE_JSON)
    }

    /** True when the current custom list originated from pre-link shared folders. */
    fun isPreLinkSeeded(): Boolean = synchronized(lock) {
        preferences.getBoolean(KEY_PRELINK_SEEDED, false)
    }

    /**
     * Atomically seeds [state] as the initial pre-link custom list when no state has been saved yet.
     * Returns true if seeded, false if the store was already initialized.
     */
    fun seedIfUninitialized(state: OfferedState.Custom): Boolean = synchronized(lock) {
        if (preferences.contains(KEY_STATE_JSON)) return@synchronized false
        writeLocked(state, preLinkSeeded = true)
        true
    }

    /** Clears all persisted P10a state (returns to untouched default). */
    fun clear() {
        synchronized(lock) {
            preferences.edit().remove(KEY_STATE_JSON).remove(KEY_PRELINK_SEEDED).commit()
            mutableState.value = OfferedState.AllStorages
            mutableVersion.value = mutableVersion.value + 1L
        }
    }

    private fun writeLocked(state: OfferedState, preLinkSeeded: Boolean) {
        val keepPreLinkFlag = preLinkSeeded && state is OfferedState.Custom
        val encoded = encodeState(state)
        preferences.edit()
            .putString(KEY_STATE_JSON, encoded)
            .putBoolean(KEY_PRELINK_SEEDED, keepPreLinkFlag)
            .commit()
        mutableState.value = state
        mutableVersion.value = mutableVersion.value + 1L
    }

    private fun readStateLocked(): OfferedState {
        val raw = preferences.getString(KEY_STATE_JSON, null) ?: return OfferedState.AllStorages
        return decodeState(raw) ?: OfferedState.AllStorages
    }

    private fun encodeState(state: OfferedState): String = JsonObject().apply {
        addProperty(FIELD_VERSION, SCHEMA_VERSION)
        when (state) {
            OfferedState.AllStorages -> addProperty(FIELD_MODE, MODE_ALL_STORAGES)
            is OfferedState.Custom -> {
                addProperty(FIELD_MODE, MODE_CUSTOM)
                val array = JsonArray()
                state.entries.forEach { entry ->
                    array.add(
                        JsonObject().apply {
                            addProperty(FIELD_ID, entry.id)
                            addProperty(FIELD_PATH, entry.path)
                            addProperty(FIELD_NAME, entry.name)
                            addProperty(FIELD_READ_ONLY, entry.readOnly)
                        },
                    )
                }
                add(FIELD_ENTRIES, array)
            }
        }
    }.toString()

    private fun decodeState(raw: String): OfferedState? {
        val root = try {
            JsonParser.parseString(raw).takeIf(JsonElement::isJsonObject)?.asJsonObject
        } catch (e: JsonParseException) {
            Timber.w(e, "OfferedStorageStateStore: unreadable JSON state, falling back to AllStorages")
            null
        }?.takeIf { it.intOrNull(FIELD_VERSION) == SCHEMA_VERSION }
        return when (root?.stringOrNull(FIELD_MODE)) {
            MODE_ALL_STORAGES -> OfferedState.AllStorages
            MODE_CUSTOM -> {
                val entries = (root.get(FIELD_ENTRIES) as? JsonArray)?.mapNotNull(::decodeEntry).orEmpty()
                OfferedState.Custom(entries)
            }
            else -> null
        }
    }

    private fun decodeEntry(element: JsonElement): OfferedEntry? {
        val obj = element.takeIf(JsonElement::isJsonObject)?.asJsonObject
        val id = obj?.stringOrNull(FIELD_ID)?.takeIf(String::isNotBlank)
        val path = obj?.stringOrNull(FIELD_PATH)?.takeIf(String::isNotBlank)
        val name = obj?.stringOrNull(FIELD_NAME)?.takeIf(String::isNotBlank)
        val valid = id != null && path != null && name != null
        return if (obj != null && valid) {
            OfferedEntry(
                id = requireNotNull(id),
                path = requireNotNull(path),
                name = requireNotNull(name),
                readOnly = obj.booleanOrNull(FIELD_READ_ONLY) ?: false,
            )
        } else {
            null
        }
    }

    private fun JsonObject.stringOrNull(key: String): String? =
        get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

    private fun JsonObject.intOrNull(key: String): Int? =
        get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asString?.toIntOrNull()

    private fun JsonObject.booleanOrNull(key: String): Boolean? =
        get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean

    companion object {
        const val PREFS_NAME = "offered_storage_state_v1"
        private const val KEY_STATE_JSON = "offered_storage_state_json"
        private const val KEY_PRELINK_SEEDED = "offered_storage_prelink_seeded"
        private const val SCHEMA_VERSION = 1

        private const val FIELD_VERSION = "v"
        private const val FIELD_MODE = "mode"
        private const val FIELD_ENTRIES = "entries"
        private const val FIELD_ID = "id"
        private const val FIELD_PATH = "path"
        private const val FIELD_NAME = "name"
        private const val FIELD_READ_ONLY = "readOnly"

        private const val MODE_ALL_STORAGES = "all_storages"
        private const val MODE_CUSTOM = "custom"
    }
}
