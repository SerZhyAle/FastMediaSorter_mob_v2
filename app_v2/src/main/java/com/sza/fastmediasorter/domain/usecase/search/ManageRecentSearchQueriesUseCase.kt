package com.sza.fastmediasorter.domain.usecase.search

import com.sza.fastmediasorter.domain.repository.UnifiedSearchRepository
import kotlinx.coroutines.flow.Flow
import javax.inject.Inject

/** Reads, records, and clears recent search query history for Unified Search. */
class ManageRecentSearchQueriesUseCase @Inject constructor(
    private val unifiedSearchRepository: UnifiedSearchRepository,
) {
    fun observe(): Flow<List<String>> =
        unifiedSearchRepository.observeRecentQueries()

    suspend fun record(query: String) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return
        unifiedSearchRepository.recordRecentQuery(trimmed)
    }

    suspend fun clear() {
        unifiedSearchRepository.clearRecentQueries()
    }
}
