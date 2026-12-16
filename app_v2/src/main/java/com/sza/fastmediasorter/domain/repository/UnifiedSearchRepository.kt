package com.sza.fastmediasorter.domain.repository

import com.sza.fastmediasorter.domain.model.search.SavedSearchEntry
import kotlinx.coroutines.flow.Flow

/** Persistence contract for Unified Search saved filters and recent queries. */
interface UnifiedSearchRepository {
    fun observeSavedSearches(): Flow<List<SavedSearchEntry>>
    suspend fun saveSearch(entry: SavedSearchEntry)
    suspend fun deleteSavedSearch(id: String)

    fun observeRecentQueries(): Flow<List<String>>
    suspend fun recordRecentQuery(query: String)
    suspend fun clearRecentQueries()
}
