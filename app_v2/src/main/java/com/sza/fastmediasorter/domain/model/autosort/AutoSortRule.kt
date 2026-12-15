package com.sza.fastmediasorter.domain.model.autosort

/** Action performed on a file matched by an auto-sort rule. */
enum class AutoSortAction {
    MOVE,
    COPY,
}

/** Match mode for filename pattern filtering. */
enum class AutoSortNameMatchMode {
    CONTAINS,
    STARTS_WITH,
}

/** Optional date-based subfolder layout inside the destination folder. */
enum class AutoSortSubfolderMode {
    NONE,
    YEAR,
    YEAR_MONTH,
}

/** Bitmask flags for media types in [AutoSortRule.mediaTypesMask]. Zero means all file types. */
object AutoSortMediaFlags {
    const val ALL = 0
    const val PHOTOS = 1 shl 0
    const val VIDEOS = 1 shl 1
    const val AUDIO = 1 shl 2
    const val DOCUMENTS = 1 shl 3
    const val ARCHIVES = 1 shl 4
}

/**
 * Saved rule that routes matching files from [sourceResourceId] into [targetResourceId]
 * (and optional [targetSubfolder] / [subfolderMode]). Ordered by [priorityOrder] ascending so
 * the first matching rule wins.
 */
data class AutoSortRule(
    val id: Long = 0,
    val name: String,
    val sourceResourceId: Long,
    val priorityOrder: Int = 0,
    val isEnabled: Boolean = true,
    val mediaTypesMask: Int = AutoSortMediaFlags.ALL,
    val namePattern: String? = null,
    val nameMatchMode: AutoSortNameMatchMode = AutoSortNameMatchMode.CONTAINS,
    val minSizeBytes: Long? = null,
    val maxSizeBytes: Long? = null,
    val minAgeDays: Int? = null,
    val maxAgeDays: Int? = null,
    val action: AutoSortAction = AutoSortAction.MOVE,
    val targetResourceId: Long,
    val targetSubfolder: String? = null,
    val subfolderMode: AutoSortSubfolderMode = AutoSortSubfolderMode.NONE,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
)
