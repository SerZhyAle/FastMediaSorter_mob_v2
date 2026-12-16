package com.sza.fastmediasorter.domain.repository

import com.sza.fastmediasorter.domain.model.autosort.AutoSortRule
import kotlinx.coroutines.flow.Flow

interface AutoSortRuleRepository {
    fun getAll(): Flow<List<AutoSortRule>>
    suspend fun getAllSync(): List<AutoSortRule>
    fun getBySourceResource(sourceResourceId: Long): Flow<List<AutoSortRule>>
    suspend fun getBySourceResourceSync(sourceResourceId: Long): List<AutoSortRule>
    suspend fun getEnabledBySourceResourceSync(sourceResourceId: Long): List<AutoSortRule>
    suspend fun getById(id: Long): AutoSortRule?
    suspend fun upsert(rule: AutoSortRule): Long
    suspend fun upsertAll(rules: List<AutoSortRule>)
    suspend fun updatePriorityOrder(id: Long, priorityOrder: Int, updatedAt: Long)
    suspend fun deleteById(id: Long)
    suspend fun deleteAll()
}
