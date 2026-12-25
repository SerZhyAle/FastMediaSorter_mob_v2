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

    companion object {
        const val BASE_CELL_DP = 96f
        const val MIN_COLUMNS = 3
        const val MAX_COLUMNS = 12
        const val DEFAULT_TASKBAR_HEIGHT_DP = 56f
        const val DEFAULT_STATUS_BAR_HEIGHT_DP = 28f
        const val DEFAULT_PAGE_INDICATOR_HEIGHT_DP = 16f
        private const val MIN_GRID_DIMENSION = 1
        private const val DEFAULT_DENSITY_FACTOR = 1f

        /** Higher [densityFactor] shrinks cells, so more columns fit across [availableWidthDp]. */
        fun columnsFor(availableWidthDp: Float, densityFactor: Float): Int {
            val safeDensity = densityFactor.takeIf { it > 0f } ?: DEFAULT_DENSITY_FACTOR
            val cellDp = BASE_CELL_DP / safeDensity
            if (cellDp <= 0f || availableWidthDp <= 0f) return MIN_COLUMNS
            return (availableWidthDp / cellDp).toInt().coerceIn(MIN_COLUMNS, MAX_COLUMNS)
        }

        /** Whole grid rows that fit inside [availableHeightDp] without clipping. */
        fun wholeRowsFor(availableHeightDp: Float, cellSizeDp: Float): Int =
            if (availableHeightDp <= 0f || cellSizeDp <= 0f) {
                0
            } else {
                (availableHeightDp / cellSizeDp).toInt().coerceAtLeast(MIN_GRID_DIMENSION)
            }

        /** Resolves a measured grid from viewport content dimensions in dp and [densityFactor]. */
        fun forViewport(
            contentWidthDp: Float,
            contentHeightDp: Float,
            densityFactor: Float,
        ): LauncherMeasuredGrid {
            val cols = columnsFor(contentWidthDp, densityFactor)
            val cellDp = if (contentWidthDp > 0f) contentWidthDp / cols else BASE_CELL_DP
            val rows = wholeRowsFor(contentHeightDp, cellDp).coerceAtLeast(MIN_GRID_DIMENSION)
            return LauncherMeasuredGrid(columns = cols, visibleRows = rows)
        }

        /** Estimates the first-screen grid from configuration dp dimensions before Home renders. */
        fun estimateForScreen(
            screenWidthDp: Int,
            screenHeightDp: Int,
            densityFactor: Float,
            taskbarHeightDp: Float = DEFAULT_TASKBAR_HEIGHT_DP,
            statusBarHeightDp: Float = DEFAULT_STATUS_BAR_HEIGHT_DP,
            pageIndicatorHeightDp: Float = DEFAULT_PAGE_INDICATOR_HEIGHT_DP,
        ): LauncherMeasuredGrid {
            val widthDp = screenWidthDp.coerceAtLeast(MIN_GRID_DIMENSION).toFloat()
            val heightDp = (
                screenHeightDp.toFloat() - taskbarHeightDp - statusBarHeightDp - pageIndicatorHeightDp
                ).coerceAtLeast(BASE_CELL_DP)
            return forViewport(widthDp, heightDp, densityFactor)
        }
    }
}
