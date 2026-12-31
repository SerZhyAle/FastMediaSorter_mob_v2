package com.sza.fastmediasorter.domain.model.launcher

/**
 * S2599: where a cell of a given width actually sits on a grid of a given column count.
 *
 * The data layer decides whether a square is free and the renderer decides where the rectangle is
 * drawn, and until this object existed each side carried its own copy of the right-edge arithmetic -
 * only the renderer's copy pulled a too-far-right cell back inside the grid. So a 2-wide gadget placed
 * in the last column was stored at a column the table found free and drawn one column to the left, on
 * top of its neighbour, both cards printing their text into the same squares.
 *
 * It lives in the domain rather than beside the renderer because the renderer's package sits in the
 * `launcherEnabled` source set, which the launcher-less flavors do not compile, while the repository
 * sits in shared code - the domain is the only place both sides and the shared unit tests can reach.
 * The same reason put the collapsed-section row arithmetic in [LauncherSectionMembership].
 */
object LauncherCellSeating {

    /** A grid narrower than this can seat nothing, so a smaller count is read as one column. */
    private const val MIN_COLUMNS = 1

    /** An empty rectangle intersects nothing, so a zero-width cell would be reported as a free square. */
    private const val MIN_SPAN = 1

    /**
     * The width the cell is drawn at: never below one square, never wider than the grid itself.
     *
     * Run this before [seatColumn]. The column a cell is pulled back to depends on the width it ends up
     * with, so a column seated against an unclamped width lands outside the grid again.
     */
    fun seatSpanW(spanW: Int, columns: Int): Int =
        spanW.coerceIn(MIN_SPAN, columns.coerceAtLeast(MIN_COLUMNS))

    /**
     * The column the cell is drawn at: [colIndex] pulled back far enough that a [spanW]-wide footprint
     * ends inside the grid, and never below zero.
     *
     * [spanW] is expected to have been through [seatSpanW]; a wider one still yields column zero rather
     * than a negative index, so a caller that forgets does not write a corrupt anchor.
     */
    fun seatColumn(colIndex: Int, spanW: Int, columns: Int): Int {
        val safeColumns = columns.coerceAtLeast(MIN_COLUMNS)
        val width = seatSpanW(spanW, safeColumns)
        return colIndex.coerceIn(0, safeColumns - width)
    }

    /**
     * S5422: re-seats the cells above the first section header on a grid of [columns] columns.
     *
     * A section repack reaches only the cells a header owns, so on a narrower grid the ones above the
     * first header kept their wide-grid columns and [seatColumn] drew one on top of its neighbour. A cell
     * that still fits stays put; one that does not takes the first free square from its own row down, and
     * every sectioned cell moves down by the rows this grew into. Stored widths are left untouched.
     *
     * [cells] are the cells of one screen. Returns only those whose position changed.
     */
    fun reflowUnsectioned(cells: List<LauncherCell>, columns: Int): List<LauncherCell> {
        val grid = columns.coerceAtLeast(MIN_COLUMNS)
        val sections = LauncherSectionMembership.sectionsInOrder(cells)
        val (head, sectioned) = cells.partition { LauncherSectionMembership.ownerOf(it, sections) == null }
        val (fitting, overflowing) = head.partition { it.colIndex + it.spanW <= grid }
        if (overflowing.isEmpty()) return emptyList()

        val seated = fitting.toMutableList()
        overflowing.sortedWith(compareBy({ it.rowIndex }, { it.colIndex }))
            .forEach { seated.add(firstFreeSeat(it, seated, grid)) }
        val headBottom = seated.maxOf { it.rowIndex + it.spanH }
        val push = sections.firstOrNull()?.let { (headBottom - it.rowIndex).coerceAtLeast(0) } ?: 0
        val pushed = sectioned.map { it.copy(rowIndex = it.rowIndex + push) }
        val before = cells.associateBy { it.id }
        return (seated + pushed).filter { it != before[it.id] }
    }

    /**
     * FMSAND-6142: returns [cells] with any overflowing unsectioned head cells seated for [columns]
     * and sections pushed below them, without mutating stored positions. Returning to a wider grid
     * restores the original head layout automatically.
     */
    fun seatUnsectioned(cells: List<LauncherCell>, columns: Int): List<LauncherCell> {
        val moved = reflowUnsectioned(cells, columns)
        if (moved.isEmpty()) return cells
        val byId = moved.associateBy { it.id }
        return cells.map { byId[it.id] ?: it }
    }

    /** Row-major from the cell's own row; the rows under [taken] are empty, so the scan always ends. */
    private fun firstFreeSeat(cell: LauncherCell, taken: List<LauncherCell>, columns: Int): LauncherCell {
        val lastColumn = columns - seatSpanW(cell.spanW, columns)
        return generateSequence(cell.rowIndex.coerceAtLeast(0)) { it + 1 }
            .flatMap { row -> (0..lastColumn).asSequence().map { cell.copy(rowIndex = row, colIndex = it) } }
            .first { candidate -> taken.none { overlap(candidate, it, columns) } }
    }

    private fun overlap(first: LauncherCell, second: LauncherCell, columns: Int): Boolean =
        first.rowIndex < second.rowIndex + second.spanH &&
            second.rowIndex < first.rowIndex + first.spanH &&
            first.colIndex < second.colIndex + seatSpanW(second.spanW, columns) &&
            second.colIndex < first.colIndex + seatSpanW(first.spanW, columns)
}
