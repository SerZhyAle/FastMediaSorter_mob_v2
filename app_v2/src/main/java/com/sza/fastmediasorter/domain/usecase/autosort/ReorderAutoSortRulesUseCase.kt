package com.sza.fastmediasorter.domain.usecase.autosort

import com.sza.fastmediasorter.domain.model.autosort.AutoSortRule
import com.sza.fastmediasorter.domain.repository.AutoSortRuleRepository
import javax.inject.Inject

/** Moves an auto-sort rule up or down in priority order inside its source folder. */
class ReorderAutoSortRulesUseCase @Inject constructor(
    private val repository: AutoSortRuleRepository,
) {
    suspend fun moveRule(sourceResourceId: Long, ruleId: Long, moveUp: Boolean) {
        val ordered = repository.getBySourceResourceSync(sourceResourceId).toMutableList()
        val index = ordered.indexOfFirst { it.id == ruleId }
        if (index < 0) return
        val targetIndex = if (moveUp) index - 1 else index + 1
        if (targetIndex !in ordered.indices) return
        val swapped = ordered.toMutableList()
        val item = swapped.removeAt(index)
        swapped.add(targetIndex, item)
        persistOrder(swapped)
    }

    private suspend fun persistOrder(rules: List<AutoSortRule>) {
        val now = System.currentTimeMillis()
        rules.forEachIndexed { idx, rule ->
            if (rule.priorityOrder != idx) {
                repository.updatePriorityOrder(rule.id, idx, now)
            }
        }
    }
}
