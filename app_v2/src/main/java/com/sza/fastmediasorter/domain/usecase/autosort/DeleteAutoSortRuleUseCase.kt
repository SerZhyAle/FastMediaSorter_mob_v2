package com.sza.fastmediasorter.domain.usecase.autosort

import com.sza.fastmediasorter.domain.repository.AutoSortRuleRepository
import javax.inject.Inject

/** Deletes a saved auto-sort rule by [ruleId]. */
class DeleteAutoSortRuleUseCase @Inject constructor(
    private val repository: AutoSortRuleRepository,
) {
    suspend operator fun invoke(ruleId: Long) {
        repository.deleteById(ruleId)
    }
}
