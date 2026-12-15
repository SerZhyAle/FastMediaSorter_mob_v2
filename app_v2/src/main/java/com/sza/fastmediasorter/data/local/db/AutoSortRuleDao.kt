package com.sza.fastmediasorter.data.local.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface AutoSortRuleDao {

    @Query("SELECT * FROM auto_sort_rules ORDER BY source_resource_id ASC, priority_order ASC, id ASC")
    fun getAll(): Flow<List<AutoSortRuleEntity>>

    @Query("SELECT * FROM auto_sort_rules ORDER BY source_resource_id ASC, priority_order ASC, id ASC")
    suspend fun getAllSync(): List<AutoSortRuleEntity>

    @Query(
        "SELECT * FROM auto_sort_rules WHERE source_resource_id = :sourceResourceId " +
            "ORDER BY priority_order ASC, id ASC"
    )
    fun getBySourceResource(sourceResourceId: Long): Flow<List<AutoSortRuleEntity>>

    @Query(
        "SELECT * FROM auto_sort_rules WHERE source_resource_id = :sourceResourceId " +
            "ORDER BY priority_order ASC, id ASC"
    )
    suspend fun getBySourceResourceSync(sourceResourceId: Long): List<AutoSortRuleEntity>

    @Query(
        "SELECT * FROM auto_sort_rules " +
            "WHERE source_resource_id = :sourceResourceId AND is_enabled = 1 " +
            "ORDER BY priority_order ASC, id ASC"
    )
    suspend fun getEnabledBySourceResourceSync(sourceResourceId: Long): List<AutoSortRuleEntity>

    @Query("SELECT * FROM auto_sort_rules WHERE id = :id")
    suspend fun getById(id: Long): AutoSortRuleEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: AutoSortRuleEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entities: List<AutoSortRuleEntity>)

    @Query("UPDATE auto_sort_rules SET priority_order = :priorityOrder, updated_at = :updatedAt WHERE id = :id")
    suspend fun updatePriorityOrder(id: Long, priorityOrder: Int, updatedAt: Long)

    @Query("DELETE FROM auto_sort_rules WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM auto_sort_rules")
    suspend fun deleteAll()
}
