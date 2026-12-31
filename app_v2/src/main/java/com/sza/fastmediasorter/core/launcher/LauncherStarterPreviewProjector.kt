package com.sza.fastmediasorter.core.launcher

import com.sza.fastmediasorter.domain.model.launcher.LauncherCell
import com.sza.fastmediasorter.domain.model.launcher.LauncherCellKind
import com.sza.fastmediasorter.domain.model.launcher.LauncherOrientation
import com.sza.fastmediasorter.domain.model.launcher.LauncherSectionMembership

/**
 * Pure Screen-0 layout projector for starter desktop previews.
 *
 * Places Screen-0 items from [LauncherStarterFitEngine.FittedStarterPlan] using
 * [LauncherStarterSets.place] and applies the same section folding and packed-header lifting
 * arithmetic as `LauncherGridGeometry.renderPlan`.
 */
object LauncherStarterPreviewProjector {

    /** A single cell positioned at its rendered row and column on Screen 0. */
    data class PreviewCellSlot(
        val item: LauncherStarterSets.StarterItem,
        val target: String,
        val renderRow: Int,
        val renderCol: Int,
        val spanW: Int,
        val spanH: Int,
        val isFoldedSection: Boolean,
        val packedSlotIndex: Int = 0,
        val packedSlotCount: Int = 0,
    )

    /** Projected Screen-0 grid dimensions and visible slots sorted in reading order. */
    data class ProjectedStarterScreen(
        val columns: Int,
        val visibleRows: Int,
        val slots: List<PreviewCellSlot>,
    )

    private const val SCREEN_ZERO = 0

    /**
     * Projects Screen-0 items of [plan] onto [grid], substituting [LauncherStarterSets.OWN_APP_TOKEN]
     * with [ownPackage] and collapsing [LauncherStarterFitEngine.FittedStarterPlan.foldedSectionTargetsScreen0].
     */
    fun projectScreen0(
        plan: LauncherStarterFitEngine.FittedStarterPlan,
        grid: LauncherMeasuredGrid,
        ownPackage: String,
    ): ProjectedStarterScreen {
        val cols = grid.safeColumns
        val screen0Items = plan.items.filter { it.screenIndex == SCREEN_ZERO }
        if (screen0Items.isEmpty()) {
            return ProjectedStarterScreen(columns = cols, visibleRows = grid.safeVisibleRows, slots = emptyList())
        }
        val placed = LauncherStarterSets.place(screen0Items, cols)
        val storedCells = placed.mapIndexed { index, entry ->
            LauncherCell(
                id = (index + 1).toLong(),
                orientation = LauncherOrientation.PORTRAIT,
                rowIndex = entry.rowIndex,
                colIndex = entry.colIndex,
                spanW = entry.spanW,
                spanH = entry.spanH,
                kind = entry.item.kind,
                target = entry.item.target.replace(LauncherStarterSets.OWN_APP_TOKEN, ownPackage),
                labelOverride = null,
                addedAt = 0L,
                screenIndex = SCREEN_ZERO,
            )
        }
        val foldedTargets = plan.foldedSectionTargetsScreen0
        val headerRows = LauncherSectionMembership.headerRows(storedCells)
        val collapsedHeaderRows = storedCells
            .filter { it.kind == LauncherCellKind.SECTION && it.target in foldedTargets }
            .map { it.rowIndex.coerceAtLeast(0) }
            .toSet()
        val drawnRowOf: (LauncherCell) -> Int? = { cell ->
            LauncherSectionMembership.renderRowFor(
                row = cell.rowIndex,
                isHeader = cell.kind == LauncherCellKind.SECTION,
                headerRows = headerRows,
                collapsedHeaderRows = collapsedHeaderRows,
            )
        }
        val sections = LauncherSectionMembership.sectionsInOrder(storedCells)
        val packed = LauncherSectionMembership.packedHeaderPositions(
            cells = storedCells,
            collapsedTargets = foldedTargets,
            columns = cols,
            renderRowOf = drawnRowOf,
        )
        val lifts = LauncherSectionMembership.packingLifts(
            cells = storedCells,
            collapsedTargets = foldedTargets,
            columns = cols,
            renderRowOf = drawnRowOf,
        )
        val slots = storedCells.mapIndexedNotNull { index, cell ->
            val drawnRow = drawnRowOf(cell) ?: return@mapIndexedNotNull null
            val isHeader = cell.kind == LauncherCellKind.SECTION
            val packedPosition = packed[cell.target]?.takeIf { isHeader }
            val owner = LauncherSectionMembership.ownerOf(cell, sections)
            val packingLift = owner?.target?.let { lifts[it] } ?: 0
            val renderRow = packedPosition?.row ?: (drawnRow - packingLift).coerceAtLeast(0)
            val renderCol = packedPosition?.col ?: cell.colIndex
            PreviewCellSlot(
                item = placed[index].item,
                target = cell.target,
                renderRow = renderRow,
                renderCol = renderCol,
                spanW = cell.spanW,
                spanH = cell.spanH,
                isFoldedSection = isHeader && cell.target in foldedTargets,
                packedSlotIndex = packedPosition?.slotIndex ?: 0,
                packedSlotCount = packedPosition?.slotCount ?: 0,
            )
        }.sortedWith(compareBy({ it.renderRow }, { it.renderCol }))
        return ProjectedStarterScreen(
            columns = cols,
            visibleRows = grid.safeVisibleRows,
            slots = slots,
        )
    }
}
