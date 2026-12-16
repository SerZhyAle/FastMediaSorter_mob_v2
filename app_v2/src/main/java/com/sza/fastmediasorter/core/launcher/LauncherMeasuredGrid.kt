package com.sza.fastmediasorter.core.launcher

import com.sza.fastmediasorter.domain.model.launcher.LauncherSectionMembership

/**
 * FMSAND-5682: measured whole-cell dimensions of one launcher desktop orientation after the
 * taskbar, status strip and display cutouts have taken their space.
 */
data class LauncherMeasuredGrid(
    val columns: Int,
    val visibleRows: Int,
) {
    val safeColumns: Int get() = columns.coerceAtLeast(MIN_GRID_DIMENSION)
    val safeVisibleRows: Int get() = visibleRows.coerceAtLeast(MIN_GRID_DIMENSION)
    val visibleCells: Int get() = safeColumns * safeVisibleRows

    /** Number of 2-column folded drawer headers that pack onto one row of this grid. */
    fun drawersPerRow(): Int =
        (safeColumns / LauncherSectionMembership.HEADER_SPAN_W).coerceAtLeast(MIN_GRID_DIMENSION)

    /** Whole rows occupied by [foldedCount] packed drawer headers on this grid. */
    fun drawerRows(foldedCount: Int): Int {
        if (foldedCount <= 0) return 0
        val perRow = drawersPerRow()
        return (foldedCount + perRow - 1) / perRow
    }

    private companion object {
        const val MIN_GRID_DIMENSION = 1
    }
}
