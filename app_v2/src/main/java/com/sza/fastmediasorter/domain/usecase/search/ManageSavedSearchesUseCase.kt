package com.sza.fastmediasorter.domain.usecase.search

import com.sza.fastmediasorter.domain.model.search.SavedSearchEntry
import com.sza.fastmediasorter.domain.model.search.UnifiedSearchFilter
import com.sza.fastmediasorter.domain.repository.UnifiedSearchRepository
import kotlinx.coroutines.flow.Flow
import java.util.UUID
import javax.inject.Inject

/** Reads, saves, and deletes reusable Saved Searches for Unified Search. */
class ManageSavedSearchesUseCase @Inject constructor(
    private val unifiedSearchRepository: UnifiedSearchRepository,
) {
    fun observe(): Flow<List<SavedSearchEntry>> =
        unifiedSearchRepository.observeSavedSearches()

    suspend fun save(
        name: String,
        filter: UnifiedSearchFilter,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        val trimmedName = name.trim()
        if (trimmedName.isEmpty() || filter.isEmpty()) return false
        val entry = SavedSearchEntry(
            id = UUID.randomUUID().toString(),
            name = trimmedName,
            query = filter.query.trim(),
            quickFilters = filter.quickFilters,
            createdAtMs = nowMs,
        )
        unifiedSearchRepository.saveSearch(entry)
        return true
    }

    suspend fun delete(id: String) {
        if (id.isBlank()) return
        unifiedSearchRepository.deleteSavedSearch(id)
    }
}
