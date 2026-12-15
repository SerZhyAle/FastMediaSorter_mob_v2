package com.sza.fastmediasorter.domain.usecase.autosort

import com.sza.fastmediasorter.domain.model.autosort.AutoSortRule
import com.sza.fastmediasorter.domain.repository.AutoSortRuleRepository
import javax.inject.Inject

/** Saves or updates an [AutoSortRule], assigning the next priority order for new rules. */
class SaveAutoSortRuleUseCase @Inject constructor(
    private val repository: AutoSortRuleRepository,
) {
    suspend operator fun invoke(rule: AutoSortRule): Long {
        val trimmedName = rule.name.trim()
        require(trimmedName.isNotEmpty()) { "Rule name must not be blank" }
        val now = System.currentTimeMillis()
        val resolvedOrder = if (rule.id == 0L) {
            val existing = repository.getBySourceResourceSync(rule.sourceResourceId)
            (existing.maxOfOrNull { it.priorityOrder } ?: -1) + 1
        } else {
            rule.priorityOrder
        }
        val toSave = rule.copy(
            name = trimmedName,
            priorityOrder = resolvedOrder,
            targetSubfolder = rule.targetSubfolder?.trim()?.takeIf { it.isNotEmpty() },
            namePattern = rule.namePattern?.trim()?.takeIf { it.isNotEmpty() },
            createdAt = if (rule.id == 0L) now else rule.createdAt,
            updatedAt = now,
        )
        return repository.upsert(toSave)
    }
}
