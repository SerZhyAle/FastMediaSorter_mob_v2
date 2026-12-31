package com.sza.fastmediasorter.domain.repository

import com.sza.fastmediasorter.domain.model.launcher.LauncherCell
import com.sza.fastmediasorter.domain.model.launcher.LauncherCellCommand
import com.sza.fastmediasorter.domain.model.launcher.LauncherCellPlacement
import com.sza.fastmediasorter.domain.model.launcher.LauncherOrientation
import kotlinx.coroutines.flow.Flow

/** Desktop-wide launcher state: what was already seeded and the resolved grid width per layout. */
data class LauncherDesktopState(
    val seededPortrait: Boolean,
    val seededLandscape: Boolean,
    val columnsPortrait: Int,
    val columnsLandscape: Int,
) {

    fun columnsFor(orientation: LauncherOrientation): Int = when (orientation) {
        LauncherOrientation.PORTRAIT -> columnsPortrait
        LauncherOrientation.LANDSCAPE -> columnsLandscape
    }

    /**
     * FMSAND-5682: true for the orientation the launcher has not drawn yet while the other one already
     * holds its desktop. It is seeded later from its own measured grid, and one cell written there now
     * would turn that seed into a no-op for good. With neither orientation seeded nothing is deferred.
     */
    fun awaitsSeed(orientation: LauncherOrientation): Boolean {
        val seeded = when (orientation) {
            LauncherOrientation.PORTRAIT -> seededPortrait
            LauncherOrientation.LANDSCAPE -> seededLandscape
        }
        return !seeded && (seededPortrait || seededLandscape)
    }

    /**
     * FMSAND-5694: where a placement the user asked for in [requested] lands. An orientation that
     * [awaitsSeed] hands it to the desktop already laid out, so the request is not refused and the
     * pending seed is not blocked.
     */
    fun placementOrientation(requested: LauncherOrientation): LauncherOrientation = when {
        !awaitsSeed(requested) -> requested
        requested == LauncherOrientation.PORTRAIT -> LauncherOrientation.LANDSCAPE
        else -> LauncherOrientation.PORTRAIT
    }
}

/**
 * S0404: persistence facade for the launcher desktop. Portrait and landscape are separate layouts,
 * so every read and placement is scoped to one [LauncherOrientation].
 */
interface LauncherDesktopRepository {

    fun observeCells(orientation: LauncherOrientation): Flow<List<LauncherCell>>

    /**
     * Inserts, or replaces the row with the same id - the edit flow needs no separate update.
     *
     * S1772: the anchor the caller names is the user's choice of place, so a blocked footprint no longer
     * gives up - the desktop's tail is pushed down until the footprint is clear, and only a cell wider
     * than [columns] is refused. A section header is exempt from the push: displacing one would duplicate
     * a header rather than make room.
     */
    suspend fun addCell(cell: LauncherCell, columns: Int): LauncherCellPlacement

    /**
     * Places [cell] wherever it fits instead of at the anchor it carries: scans row-major from the top
     * and takes the first anchor whose whole `spanW x spanH` footprint is clear, appending a new row
     * below the last occupied one when no existing row has room. The caller therefore never names a
     * row or a column - the entry point that needs this (adding a widget from Settings) has no grid on
     * screen to point at.
     *
     * [columns] is a parameter rather than repository state for the same reason [addCell] does not
     * enforce the right edge: the column count belongs to the screen currently rendering the desktop,
     * not to the stored desktop, and the two orientations resolve it differently.
     *
     * Returns null like [addCell], but here null means "could not place at all", not "the requested
     * anchor was taken" - with the append-a-row fallback that is only reachable on a non-positive
     * [columns].
     */
    suspend fun addCellInFirstFreeSlot(cell: LauncherCell, columns: Int): Long?

    /**
     * S2018: places [cell] inside the section keyed [sectionKey] and nowhere else.
     *
     * Deliberately without the grid-wide fallback [addCellInFirstFreeSlot] ends in. That fallback is
     * what made a bulk import land in whichever section still had a gap - on a dense desktop the first
     * free squares sit inside the widgets and resources sections, so "first free slot" and "the section
     * the caller asked for" are different places. When the section is full this pushes the rows below it
     * down and seats the cell in the row that frees up, growing the section instead of leaving it.
     *
     * Returns null when the section has no header on this orientation: creating one is a placement
     * decision of its own, and the caller owns the label it would carry.
     */
    suspend fun addCellInSection(cell: LauncherCell, columns: Int, sectionKey: String): Long?

    /**
     * S4357: places [cell] outside any section on [cell]'s screen.
     *
     * Scans for an anchor above the first section header of [cell.orientation] and [cell.screenIndex].
     * When space above the first header is exhausted (or when the first header is at row 0), pushes
     * all rows starting at the first header down by [cell.spanH] to open an unsectioned row directly
     * above the first header, seating [cell] at that row.
     *
     * When the screen holds no section headers, falls back to [addCellInFirstFreeSlot].
     */
    suspend fun addCellOutsideSections(cell: LauncherCell, columns: Int): Long? =
        addCellInFirstFreeSlot(cell, columns)

    suspend fun removeCell(id: Long)

    /** Removes a shortcut and closes its contiguous gap without moving other sections. */
    suspend fun removeCellAndCloseGap(id: Long, columns: Int)

    /**
     * S2301: moves the cell [cellId] of [orientation] onto [screenIndex], which is what the edit-mode
     * menu offers per screen. Returns whether anything moved - false for an unknown id, for a cell of
     * another orientation, and for the screen the cell already occupies.
     *
     * A `SECTION` header takes its whole block with it (owner ruling 2026-09-01): the header alone would
     * leave its cells behind, where the positional membership rule hands them to the section above.
     * The block keeps its own rows and columns relative to its header and lands below everything already
     * on the target screen - a group that arrives repacked is no longer the arrangement the user built.
     *
     * Any other cell takes the first free anchor of the target screen rather than its own coordinates:
     * screens carry independent coordinates, so the old anchor is occupied on the target screen as often
     * as not, and one predictable rule beats two (strategic ADR-3).
     *
     * [columns] belongs to the screen currently rendering the desktop, same contract as [addCell].
     */
    suspend fun moveCellToScreen(
        orientation: LauncherOrientation,
        cellId: Long,
        screenIndex: Int,
        columns: Int,
    ): Boolean

    /**
     * S1642: brings every stored section header to the one span a header is stored and drawn at.
     *
     * Not a Room migration and deliberately not one: no column changes, only values written by an earlier
     * build. The owner ruled on 2026-08-15 that the compact geometry applies to every desktop at once,
     * testing desktops included, and that no migration be written for it (strategic §6.3). Narrowing a
     * header only ever frees squares, so no shortcut moves and nothing can be overlapped by it.
     *
     * Idempotent - safe to call on every launcher start, including before the seed decides it has nothing
     * to do.
     */
    suspend fun normalizeSectionSpans()

    /**
     * Moves a cell's anchor. Returns whether it moved. Three outcomes, in this order:
     *
     * 1. The whole `spanW x spanH` footprint is free - the cell takes it.
     * 2. Exactly one cell blocks it and has the **same** footprint - the two trade anchors, each landing
     *    on the rectangle the other already held (owner decision 2026-07-17).
     * 3. Anything else - the move is refused.
     *
     * Case 3 is the interesting one, and it is why swapping is restricted to equal footprints: a 2x2
     * gadget cannot take a 1x1 shortcut's place without landing on that shortcut's neighbours, so a
     * general "swap" would trade one overlap for another. An equal-footprint trade cannot, because both
     * rectangles were already free of every other cell by the standing invariant. That invariant is what
     * all of this protects: **cells never overlap**, at any point, so no rendering or hit-test has to
     * cope with two cells claiming one square.
     *
     * S2599: [colIndex] is seated before any of the three outcomes is decided - a wide cell dropped near
     * the right edge lands at the last column its own width fits in, which is where the renderer draws it
     * either way. Unseated, the overlap lookup asked about a rectangle that runs off the grid, found it
     * free, and the cell was drawn one column to the left on top of its neighbour. [columns] belongs to
     * the screen currently rendering the desktop, not to the stored desktop, the same contract
     * [addCellInFirstFreeSlot] documents.
     */
    suspend fun moveCell(
        id: Long,
        rowIndex: Int,
        colIndex: Int,
        columns: Int,
        targetScreenIndex: Int? = null,
    ): Boolean

    /**
     * Changes a cell's footprint at its current anchor, but only onto free space: the new
     * `spanW x spanH` must not overlap another cell (the cell's own current squares are excluded, so
     * growth into them is allowed). Returns whether it resized. Same no-overlap invariant as [moveCell];
     * the caller (the resize gesture) reverts to the last valid size when this returns false.
     *
     * S2599: [spanW] is capped at the distance from the cell's own anchor to the right edge of a
     * [columns]-wide grid. The anchor does not move - the resize handle grows the cell rightwards from a
     * fixed corner - so a width that would run off the grid is narrowed rather than seated elsewhere. A
     * cap that lands back on the current size returns false, exactly as an unchanged size does.
     */
    suspend fun resizeCell(id: Long, spanW: Int, spanH: Int, columns: Int): Boolean

    /**
     * Repoints a cell at new content without moving or resizing it. Geometry is untouched, so the
     * no-overlap invariant cannot be violated and no overlap check is needed. Returns whether the cell
     * existed.
     */
    suspend fun updateCellTarget(id: Long, target: String): Boolean

    suspend fun updateCellLabel(id: Long, labelOverride: String?): Boolean

    /**
     * S1742 §04.1: exchanges a section block (the header and its owned cells) with an adjacent section block
     * in [orientation]. Returns whether the swap occurred (false if no adjacent section exists).
     */
    suspend fun swapSectionBlock(orientation: LauncherOrientation, sectionCellId: Long, moveUp: Boolean): Boolean

    /**
     * S3204: relocates a whole section block (the header and every cell it owns) to [targetRow] on
     * [orientation] in one transaction. Internal cell geometry is preserved, and remaining rows on the
     * screen are compacted without gaps. Returns whether any cell moved (false for invalid target or no-op).
     */
    suspend fun relocateSectionBlock(
        orientation: LauncherOrientation,
        sectionCellId: Long,
        targetRow: Int,
    ): Boolean

    /**
     * S2222: deletes the section header with cell id [sectionCellId] together with every cell it owns on
     * [orientation], in one transaction. Returns the `target` of every removed row read inside that
     * transaction (S2217 pattern - the caller clears stored configured-widget instances); cells below the
     * section move up so no multi-row hole remains. Returns an empty list when the id is not a section
     * header of this orientation. Block membership is [LauncherSectionMembership.ownerOf] - S1428
     * positional membership, the same rule the swap and the renderer read.
     */
    suspend fun removeSection(orientation: LauncherOrientation, sectionCellId: Long): List<String>

    /**
     * S2222: repacks the cells owned by the section header [sectionCellId] densely in their current visual
     * order (stored row, then column), starting at the first cell after the header on its own row
     * ([LauncherSectionMembership.HEADER_SPAN_W]), first-fit row-major respecting each cell's span and the
     * passed [columns]. Everything below the section shifts by the height difference the repack causes.
     * Returns whether any row or column changed - false for an unknown id or a section with no owned
     * cells. [columns] belongs to the rendering screen, same contract as [addCell].
     */
    suspend fun resortSection(orientation: LauncherOrientation, sectionCellId: Long, columns: Int): Boolean

    /**
     * Places [cells] only when this orientation has never been seeded and holds no cells.
     * Returns whether it seeded, so a profile change can never overwrite a desktop the user owns.
     */
    suspend fun seedIfEmpty(orientation: LauncherOrientation, cells: List<LauncherCell>): Boolean

    /**
     * Drops every cell of BOTH orientations together with the desktop-wide state row, so the seeded
     * flags and the stored column widths go with it. A later [seedIfEmpty] therefore seeds again -
     * that is what makes the one-time starter set repeatable for a reset. Read [state] before calling
     * this: the column widths are gone afterwards.
     *
     * S2217: returns the `target` column of every row the delete removed, read inside the same
     * transaction, so the reset can clear whatever those rows pointed at - a configured widget cell
     * is the only thing that still knows its instance token, and after this call nothing does.
     */
    suspend fun clearAll(): List<String>

    suspend fun state(): LauncherDesktopState

    suspend fun updateColumns(orientation: LauncherOrientation, columns: Int)

    /**
     * FMSAND-6142: stores [columns] for [orientation] only when no positive count is stored yet,
     * returning the resulting persisted count. Prevents a slow seed from overwriting a newer
     * measured width written concurrently.
     */
    suspend fun updateColumnsIfUnset(orientation: LauncherOrientation, columns: Int): Int {
        val current = state()
        val existing = when (orientation) {
            LauncherOrientation.PORTRAIT -> current.columnsPortrait
            LauncherOrientation.LANDSCAPE -> current.columnsLandscape
        }
        if (existing > 0) return existing
        updateColumns(orientation, columns)
        return columns
    }
}

/**
 * The placement every automatically added application tile shares: the Android apps section first, the
 * imported-apps Desktop section second, and the whole-grid scan only when neither header exists.
 *
 * [LauncherDesktopRepository.addCellInFirstFreeSlot] alone was the defect: on a seeded desktop the first
 * free squares sit inside the widgets and resources sections, and membership is positional, so a newly
 * installed app or a pinned shortcut read as a resource.
 */
suspend fun LauncherDesktopRepository.addCellInAppSection(cell: LauncherCell, columns: Int): Long? =
    addCellInSection(cell, columns, LauncherCellCommand.SECTION_ANDROID_APPS)
        ?: addCellInSection(cell, columns, LauncherCellCommand.SECTION_DESKTOP)
        ?: addCellInFirstFreeSlot(cell, columns)
