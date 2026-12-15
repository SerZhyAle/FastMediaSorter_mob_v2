package com.sza.fastmediasorter.data.repository

import com.sza.fastmediasorter.data.local.db.AutoSortRuleDao
import com.sza.fastmediasorter.data.local.db.AutoSortRuleEntity
import com.sza.fastmediasorter.domain.model.autosort.AutoSortAction
import com.sza.fastmediasorter.domain.model.autosort.AutoSortNameMatchMode
import com.sza.fastmediasorter.domain.model.autosort.AutoSortRule
import com.sza.fastmediasorter.domain.model.autosort.AutoSortSubfolderMode
import com.sza.fastmediasorter.domain.repository.AutoSortRuleRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AutoSortRuleRepositoryImpl @Inject constructor(
    private val dao: AutoSortRuleDao,
) : AutoSortRuleRepository {

    override fun getAll(): Flow<List<AutoSortRule>> =
        dao.getAll().map { entities -> entities.map { it.toDomain() } }

    override suspend fun getAllSync(): List<AutoSortRule> =
        dao.getAllSync().map { it.toDomain() }

    override fun getBySourceResource(sourceResourceId: Long): Flow<List<AutoSortRule>> =
        dao.getBySourceResource(sourceResourceId).map { entities -> entities.map { it.toDomain() } }

    override suspend fun getBySourceResourceSync(sourceResourceId: Long): List<AutoSortRule> =
        dao.getBySourceResourceSync(sourceResourceId).map { it.toDomain() }

    override suspend fun getEnabledBySourceResourceSync(sourceResourceId: Long): List<AutoSortRule> =
        dao.getEnabledBySourceResourceSync(sourceResourceId).map { it.toDomain() }

    override suspend fun getById(id: Long): AutoSortRule? =
        dao.getById(id)?.toDomain()

    override suspend fun upsert(rule: AutoSortRule): Long =
        dao.upsert(rule.toEntity())

    override suspend fun upsertAll(rules: List<AutoSortRule>) =
        dao.upsertAll(rules.map { it.toEntity() })

    override suspend fun updatePriorityOrder(id: Long, priorityOrder: Int, updatedAt: Long) =
        dao.updatePriorityOrder(id, priorityOrder, updatedAt)

    override suspend fun deleteById(id: Long) =
        dao.deleteById(id)

    override suspend fun deleteAll() =
        dao.deleteAll()

    private fun AutoSortRuleEntity.toDomain(): AutoSortRule = AutoSortRule(
        id = id,
        name = name,
        sourceResourceId = sourceResourceId,
        priorityOrder = priorityOrder,
        isEnabled = isEnabled,
        mediaTypesMask = mediaTypesMask,
        namePattern = namePattern,
        nameMatchMode = runCatching { AutoSortNameMatchMode.valueOf(nameMatchMode) }
            .getOrDefault(AutoSortNameMatchMode.CONTAINS),
        minSizeBytes = minSizeBytes,
        maxSizeBytes = maxSizeBytes,
        minAgeDays = minAgeDays,
        maxAgeDays = maxAgeDays,
        action = runCatching { AutoSortAction.valueOf(action) }
            .getOrDefault(AutoSortAction.MOVE),
        targetResourceId = targetResourceId,
        targetSubfolder = targetSubfolder,
        subfolderMode = runCatching { AutoSortSubfolderMode.valueOf(subfolderMode) }
            .getOrDefault(AutoSortSubfolderMode.NONE),
        createdAt = createdAt,
        updatedAt = updatedAt,
    )

    private fun AutoSortRule.toEntity(): AutoSortRuleEntity = AutoSortRuleEntity(
        id = id,
        name = name,
        sourceResourceId = sourceResourceId,
        priorityOrder = priorityOrder,
        isEnabled = isEnabled,
        mediaTypesMask = mediaTypesMask,
        namePattern = namePattern,
        nameMatchMode = nameMatchMode.name,
        minSizeBytes = minSizeBytes,
        maxSizeBytes = maxSizeBytes,
        minAgeDays = minAgeDays,
        maxAgeDays = maxAgeDays,
        action = action.name,
        targetResourceId = targetResourceId,
        targetSubfolder = targetSubfolder,
        subfolderMode = subfolderMode.name,
        createdAt = createdAt,
        updatedAt = updatedAt,
    )
}
