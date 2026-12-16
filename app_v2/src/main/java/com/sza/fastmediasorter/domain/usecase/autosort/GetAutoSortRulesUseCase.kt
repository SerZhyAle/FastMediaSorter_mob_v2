package com.sza.fastmediasorter.domain.usecase.autosort

import com.sza.fastmediasorter.domain.model.autosort.AutoSortRule
import com.sza.fastmediasorter.domain.repository.AutoSortRuleRepository
import kotlinx.coroutines.flow.Flow
import javax.inject.Inject

/** Reads auto-sort rules globally or scoped to one source resource, ordered by priority. */
class GetAutoSortRulesUseCase @Inject constructor(
    private val repository: AutoSortRuleRepository,
) {
    operator fun invoke(sourceResourceId: Long? = null): Flow<List<AutoSortRule>> =
        if (sourceResourceId != null) {
            repository.getBySourceResource(sourceResourceId)
        } else {
            repository.getAll()
        }

    suspend fun getBySourceSync(sourceResourceId: Long): List<AutoSortRule> =
        repository.getBySourceResourceSync(sourceResourceId)

    suspend fun getAllSync(): List<AutoSortRule> =
        repository.getAllSync()
}
