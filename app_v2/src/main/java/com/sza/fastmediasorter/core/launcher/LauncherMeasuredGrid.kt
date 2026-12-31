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

    /** Number of folded drawer headers that pack onto one row of this grid. */
    fun drawersPerRow(): Int =
        LauncherSectionMembership.maxPackedDrawersPerRow(safeColumns)

    /** Whole rows occupied by [foldedCount] packed drawer headers on this grid. */
    fun drawerRows(foldedCount: Int): Int {
        if (foldedCount <= 0) return 0
        val perRow = drawersPerRow()
        return (foldedCount + perRow - 1) / perRow
    }

    /** Measured window inputs matching LauncherDesktopGeometryManager for accurate grid estimates. */
    data class ViewportSpec(
        val windowWidthDp: Float,
        val windowHeightDp: Float,
        val densityFactor: Float,
        val configScreenWidthDp: Float = windowWidthDp,
        val horizontalInsetsDp: Float = 0f,
        val topChromeDp: Float = DEFAULT_STATUS_BAR_HEIGHT_DP,
        val bottomInsetDp: Float = 0f,
        val gridSidePaddingDp: Float = DEFAULT_GRID_SIDE_PADDING_DP,
        val taskbarRows: Int = DEFAULT_TASKBAR_ROWS,
        val isTaskbarVertical: Boolean = false,
        val isTaskbarTop: Boolean = false,
        val strongFocusFrame: Boolean = false,
    )

    companion object {
        const val BASE_CELL_DP = 96f
        const val MIN_COLUMNS = 3
        const val MAX_COLUMNS = 12
        const val DEFAULT_TASKBAR_HEIGHT_DP = 56f
        const val DEFAULT_STATUS_BAR_HEIGHT_DP = 28f
        const val DEFAULT_PAGE_INDICATOR_HEIGHT_DP = 16f
        const val DEFAULT_GRID_SIDE_PADDING_DP = 4f
        const val DEFAULT_TASKBAR_ROWS = 1
        private const val MIN_GRID_DIMENSION = 1
        private const val DEFAULT_DENSITY_FACTOR = 1f
        private const val MIN_CHROME_SCALE = 1.0f
        private const val MAX_CHROME_SCALE = 1.7f
        private const val BASE_PAGE_DOT_SIZE_DP = 8f
        private const val PAGE_INDICATOR_VERTICAL_PADDING_DP = 8f
        private const val TV_MIN_PAGE_DOT_DP = 12f
        private const val TV_MAX_PAGE_DOT_DP = 16f
        private const val BOTH_SIDES = 2f

        /** Higher [densityFactor] shrinks cells, so more columns fit across [availableWidthDp]. */
        fun columnsFor(availableWidthDp: Float, densityFactor: Float): Int {
            val safeDensity = densityFactor.takeIf { it > 0f } ?: DEFAULT_DENSITY_FACTOR
            val cellDp = BASE_CELL_DP / safeDensity
            if (cellDp <= 0f || availableWidthDp <= 0f) return MIN_COLUMNS
            return (availableWidthDp / cellDp).toInt().coerceIn(MIN_COLUMNS, MAX_COLUMNS)
        }

        /** Chrome scale factor mirroring LauncherGridGeometry.chromeMetricsDp. */
        fun chromeScale(windowWidthDp: Float, densityFactor: Float): Float {
            val cols = columnsFor(windowWidthDp, densityFactor)
            val cellDp = if (cols > 0 && windowWidthDp > 0f) windowWidthDp / cols else BASE_CELL_DP
            return (cellDp / BASE_CELL_DP).coerceIn(MIN_CHROME_SCALE, MAX_CHROME_SCALE)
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

        /**
         * Estimates the first-screen grid using the same insets, side padding, taskbar rows/edge,
         * chrome scale, and page-indicator reservation as LauncherDesktopGeometryManager.
         */
        fun estimateForViewport(spec: ViewportSpec): LauncherMeasuredGrid {
            val scale = chromeScale(spec.configScreenWidthDp, spec.densityFactor)
            val safeRows = spec.taskbarRows.coerceAtLeast(DEFAULT_TASKBAR_ROWS)
            val taskbarThicknessDp = DEFAULT_TASKBAR_HEIGHT_DP * scale * safeRows
            val pageDotDp = (BASE_PAGE_DOT_SIZE_DP * scale).let {
                if (spec.strongFocusFrame) it.coerceIn(TV_MIN_PAGE_DOT_DP, TV_MAX_PAGE_DOT_DP) else it
            }
            val pageIndicatorDp = if (spec.isTaskbarTop) 0f else pageDotDp + PAGE_INDICATOR_VERTICAL_PADDING_DP
            val safeWidthDp = (spec.windowWidthDp - spec.horizontalInsetsDp).coerceAtLeast(0f)
            val safeHeightDp = (spec.windowHeightDp - spec.topChromeDp - spec.bottomInsetDp).coerceAtLeast(0f)
            val outerGridWidthDp = if (spec.isTaskbarVertical) safeWidthDp - taskbarThicknessDp else safeWidthDp
            val outerGridHeightDp = if (spec.isTaskbarVertical) safeHeightDp else safeHeightDp - taskbarThicknessDp
            val contentWidthDp = (outerGridWidthDp - BOTH_SIDES * spec.gridSidePaddingDp)
                .coerceAtLeast(MIN_GRID_DIMENSION.toFloat())
            val contentHeightDp = (outerGridHeightDp - pageIndicatorDp).coerceAtLeast(BASE_CELL_DP)
            return forViewport(contentWidthDp, contentHeightDp, spec.densityFactor)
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
