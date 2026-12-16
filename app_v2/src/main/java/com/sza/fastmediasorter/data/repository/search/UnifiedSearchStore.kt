package com.sza.fastmediasorter.data.repository.search

import android.content.Context
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.google.gson.Gson
import com.google.gson.JsonSyntaxException
import com.google.gson.reflect.TypeToken
import com.sza.fastmediasorter.domain.model.search.SavedSearchEntry
import com.sza.fastmediasorter.domain.repository.UnifiedSearchRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

private val Context.unifiedSearchDataStore by preferencesDataStore(
    name = "unified_search_prefs",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

/**
 * DataStore-backed persistence for Unified Search saved filters and recent query history.
 * Scoped to its own file so search state stays isolated from global app settings and requires
 * no Room schema migration.
 */
@Singleton
class UnifiedSearchStore @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val gson: Gson,
) : UnifiedSearchRepository {

    private val savedSearchListType =
        TypeToken.getParameterized(List::class.java, SavedSearchEntry::class.java).type
    private val stringListType =
        TypeToken.getParameterized(List::class.java, String::class.java).type

    override fun observeSavedSearches(): Flow<List<SavedSearchEntry>> =
        context.unifiedSearchDataStore.data.map { prefs ->
            decodeSavedSearches(prefs[KEY_SAVED_SEARCHES])
        }

    override suspend fun saveSearch(entry: SavedSearchEntry) {
        context.unifiedSearchDataStore.edit { prefs ->
            val existing = decodeSavedSearches(prefs[KEY_SAVED_SEARCHES])
            val updated: List<SavedSearchEntry> = (listOf(entry) + existing.filterNot { it.id == entry.id })
                .take(MAX_SAVED_SEARCHES)
            prefs[KEY_SAVED_SEARCHES] = gson.toJson(updated)
        }
    }

    override suspend fun deleteSavedSearch(id: String) {
        context.unifiedSearchDataStore.edit { prefs ->
            val existing = decodeSavedSearches(prefs[KEY_SAVED_SEARCHES])
            val updated: List<SavedSearchEntry> = existing.filterNot { it.id == id }
            if (updated.isEmpty()) {
                prefs.remove(KEY_SAVED_SEARCHES)
            } else {
                prefs[KEY_SAVED_SEARCHES] = gson.toJson(updated)
            }
        }
    }

    override fun observeRecentQueries(): Flow<List<String>> =
        context.unifiedSearchDataStore.data.map { prefs ->
            decodeRecentQueries(prefs[KEY_RECENT_QUERIES])
        }

    override suspend fun recordRecentQuery(query: String) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return
        context.unifiedSearchDataStore.edit { prefs ->
            val existing = decodeRecentQueries(prefs[KEY_RECENT_QUERIES])
            val updatedQueries: List<String> = (
                listOf(trimmed) + existing.filterNot { it.equals(trimmed, ignoreCase = true) }
                ).take(MAX_RECENT_QUERIES)
            prefs[KEY_RECENT_QUERIES] = gson.toJson(updatedQueries)
        }
    }

    override suspend fun clearRecentQueries() {
        context.unifiedSearchDataStore.edit { prefs ->
            prefs.remove(KEY_RECENT_QUERIES)
        }
    }

    private fun decodeSavedSearches(raw: String?): List<SavedSearchEntry> {
        if (raw.isNullOrBlank()) return emptyList()
        return try {
            val parsed: List<SavedSearchEntry?>? = gson.fromJson(raw, savedSearchListType)
            parsed.orEmpty()
                .filterNotNull()
                .filter { it.id.isNotBlank() && it.name.isNotBlank() }
        } catch (exception: JsonSyntaxException) {
            Timber.w(exception, "UnifiedSearchStore: discarding malformed saved searches JSON")
            emptyList()
        }
    }

    private fun decodeRecentQueries(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return try {
            val parsed: List<String?>? = gson.fromJson(raw, stringListType)
            parsed.orEmpty()
                .filterNotNull()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
        } catch (exception: JsonSyntaxException) {
            Timber.w(exception, "UnifiedSearchStore: discarding malformed recent queries JSON")
            emptyList()
        }
    }

    private companion object {
        const val MAX_SAVED_SEARCHES = 50
        const val MAX_RECENT_QUERIES = 15
        val KEY_SAVED_SEARCHES = stringPreferencesKey("saved_searches_json")
        val KEY_RECENT_QUERIES = stringPreferencesKey("recent_queries_json")
    }
}
