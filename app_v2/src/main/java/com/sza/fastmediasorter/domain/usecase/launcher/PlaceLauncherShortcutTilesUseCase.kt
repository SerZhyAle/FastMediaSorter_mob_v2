package com.sza.fastmediasorter.domain.usecase.launcher

import com.sza.fastmediasorter.core.util.warnUnlessCancellation
import com.sza.fastmediasorter.domain.model.launcher.LauncherCell
import com.sza.fastmediasorter.domain.model.launcher.LauncherCellCommand
import com.sza.fastmediasorter.domain.model.launcher.LauncherCellKind
import com.sza.fastmediasorter.domain.model.launcher.LauncherOrientation
import com.sza.fastmediasorter.domain.repository.LauncherDesktopRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * S2859: the one placement path into the launcher's Resources section - encoded shortcut targets
 * in, tiles in both orientations out.
 *
 * Extracted from [SyncEnabledResourceTilesUseCase]'s private placement loop (strategic ADR-5): the
 * aggregate sync and the add-resource flow must not grow second copies of the section-first rule,
 * because copies of a placement rule drift the way the add-resource finalizer's five copies did.
 * What a target means is the caller's business - this class only decides where the cell lands.
 *
 * Failing here leaves the desktop exactly as it was: the call may run next to the sync on the
 * collector of a Home-surface ViewModel, where a thrown Room exception would cancel the whole
 * `viewModelScope` and take the desktop's own cell stream down with it.
 *
 * @return true when every target was placed or was already present; false when a read or a write
 * failed, so a caller keeping its own baseline (the aggregate sync, the once-flag backfill) leaves
 * its accounting untouched and retries on the next pass.
 */
class PlaceLauncherShortcutTilesUseCase @Inject constructor(
    private val desktop: LauncherDesktopRepository,
    private val resolveColumns: ResolveLauncherColumnsUseCase,
) {
    /**
     * [sectionOnly] drops the free-slot fallback (S4088): an in-app creation must not seed cells into a
     * desktop that was never laid out, or into a build whose launcher has no Resources header at all.
     */
    suspend operator fun invoke(
        targets: Collection<String>,
        screenIndex: Int = 0,
        sectionOnly: Boolean = false,
    ): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            if (targets.isEmpty()) return@runCatching true

            placementMutex.withLock { placeMissing(targets, screenIndex, sectionOnly) }
            true
        }.onFailure { it.warnUnlessCancellation("Launcher shortcut tile placement failed; desktop left as it is") }
            .getOrDefault(false)
    }

    private suspend fun placeMissing(targets: Collection<String>, screenIndex: Int, sectionOnly: Boolean) {
        val state = desktop.state()
        val orientations = listOf(
            Triple(LauncherOrientation.PORTRAIT, state.columnsPortrait, state.seededPortrait),
            Triple(LauncherOrientation.LANDSCAPE, state.columnsLandscape, state.seededLandscape),
        )
        val now = System.currentTimeMillis()

        for ((orientation, storedColumns, seeded) in orientations) {
            if (!seeded) continue
            val columns = resolveColumns(orientation, storedColumns)
            val existingCells = desktop.observeCells(orientation).first()
            val existingTargets = existingCells.mapTo(mutableSetOf()) { it.target }
            val targetScreenIndex = resolveResourcesSectionScreenIndex(existingCells, screenIndex)

            for (target in targets) {
                if (target !in existingTargets) {
                    placeTile(orientation, target, columns, now, targetScreenIndex, sectionOnly)
                }
            }
        }
    }

    /**
     * FMSAND-5746: the user may have moved the Resources section to another screen (`screenIndex > 0`).
     * Prefer [defaultScreenIndex] when it already holds the header; otherwise target the lowest screen
     * carrying `SECTION_RESOURCES` so [LauncherDesktopRepository.addCellInSection] finds it there.
     */
    private fun resolveResourcesSectionScreenIndex(
        existingCells: List<LauncherCell>,
        defaultScreenIndex: Int,
    ): Int {
        val sectionHeaderTarget = LauncherCellCommand.Section(LauncherCellCommand.SECTION_RESOURCES).encode()
        val matchingHeaders = existingCells.filter { cell ->
            cell.kind == LauncherCellKind.SECTION && (
                cell.target == sectionHeaderTarget ||
                    cell.target.endsWith(":${LauncherCellCommand.SECTION_RESOURCES}") ||
                    cell.target == LauncherCellCommand.SECTION_RESOURCES
                )
        }
        if (matchingHeaders.any { it.screenIndex == defaultScreenIndex }) {
            return defaultScreenIndex
        }
        return matchingHeaders.minByOrNull { it.screenIndex }?.screenIndex ?: defaultScreenIndex
    }

    /**
     * The resources section first, the whole grid only as a fallback (S2564 strategic ADR-5).
     *
     * [LauncherDesktopRepository.addCellInSection] grows the band when the section is full (S2018),
     * which is what keeps the tile under its own header. Null means this desktop carries no
     * resources header at all - the user deleted it - and the free-slot scan is then the honest
     * answer; it prefers the same section by itself whenever one does exist (S1760).
     */
    private suspend fun placeTile(
        orientation: LauncherOrientation,
        target: String,
        columns: Int,
        now: Long,
        screenIndex: Int,
        sectionOnly: Boolean,
    ) {
        val cell = LauncherCell(
            id = 0,
            orientation = orientation,
            screenIndex = screenIndex,
            rowIndex = 0,
            colIndex = 0,
            spanW = 1,
            spanH = 1,
            kind = LauncherCellKind.SHORTCUT,
            target = target,
            labelOverride = null,
            addedAt = now,
        )
        val placedInSection = desktop.addCellInSection(cell, columns, LauncherCellCommand.SECTION_RESOURCES)
        if (placedInSection == null && !sectionOnly) desktop.addCellInFirstFreeSlot(cell, columns)
    }

    private companion object {
        // Shared by every instance: two concurrent passes would each find the tile missing and both add it.
        val placementMutex = Mutex()
    }
}
