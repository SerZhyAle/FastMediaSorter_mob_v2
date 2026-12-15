package com.sza.fastmediasorter.data.local.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import com.sza.fastmediasorter.domain.model.autosort.AutoSortMediaFlags

@Entity(
    tableName = "auto_sort_rules",
    foreignKeys = [
        ForeignKey(
            entity = ResourceEntity::class,
            parentColumns = ["id"],
            childColumns = ["source_resource_id"],
            onDelete = ForeignKey.CASCADE
        ),
        ForeignKey(
            entity = ResourceEntity::class,
            parentColumns = ["id"],
            childColumns = ["target_resource_id"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index(value = ["source_resource_id"], name = "idx_auto_sort_source"),
        Index(value = ["target_resource_id"], name = "idx_auto_sort_target"),
        Index(value = ["source_resource_id", "priority_order"], name = "idx_auto_sort_source_priority")
    ]
)
data class AutoSortRuleEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,

    @ColumnInfo(name = "name")
    val name: String,

    @ColumnInfo(name = "source_resource_id")
    val sourceResourceId: Long,

    @ColumnInfo(name = "priority_order")
    val priorityOrder: Int = 0,

    @ColumnInfo(name = "is_enabled")
    val isEnabled: Boolean = true,

    @ColumnInfo(name = "media_types_mask")
    val mediaTypesMask: Int = AutoSortMediaFlags.ALL,

    @ColumnInfo(name = "name_pattern")
    val namePattern: String? = null,

    @ColumnInfo(name = "name_match_mode")
    val nameMatchMode: String = "CONTAINS",

    @ColumnInfo(name = "min_size_bytes")
    val minSizeBytes: Long? = null,

    @ColumnInfo(name = "max_size_bytes")
    val maxSizeBytes: Long? = null,

    @ColumnInfo(name = "min_age_days")
    val minAgeDays: Int? = null,

    @ColumnInfo(name = "max_age_days")
    val maxAgeDays: Int? = null,

    @ColumnInfo(name = "action")
    val action: String = "MOVE",

    @ColumnInfo(name = "target_resource_id")
    val targetResourceId: Long,

    @ColumnInfo(name = "target_subfolder")
    val targetSubfolder: String? = null,

    @ColumnInfo(name = "subfolder_mode")
    val subfolderMode: String = "NONE",

    @ColumnInfo(name = "created_at")
    val createdAt: Long = 0L,

    @ColumnInfo(name = "updated_at")
    val updatedAt: Long = 0L
)
