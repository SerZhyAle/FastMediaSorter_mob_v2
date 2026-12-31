package com.sza.fastmediasorter.domain.model.launcher

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * S2599: the one rule the repository and the renderer both seat a cell by.
 *
 * The defect this covers was invisible to both sides on its own - each answered consistently, and only
 * the pair disagreed. So every case here states the drawn rectangle, which is the thing the user sees
 * and the thing the occupancy check has to be asking about.
 */
class LauncherCellSeatingTest {

    @Test
    fun `a cell that already fits is left where it was asked for`() {
        assertEquals(2, LauncherCellSeating.seatColumn(colIndex = 2, spanW = 1, columns = 5))
        assertEquals(2, LauncherCellSeating.seatColumn(colIndex = 2, spanW = 2, columns = 5))
        assertEquals(2, LauncherCellSeating.seatSpanW(spanW = 2, columns = 5))
    }

    @Test
    fun `a two-wide cell asked for the last column is pulled back one`() {
        // The reported case: five columns, the "+" tapped in the last one, a 2-wide gadget placed there.
        assertEquals(3, LauncherCellSeating.seatColumn(colIndex = 4, spanW = 2, columns = 5))
    }

    @Test
    fun `a one-wide cell may sit in the last column`() {
        assertEquals(4, LauncherCellSeating.seatColumn(colIndex = 4, spanW = 1, columns = 5))
    }

    @Test
    fun `a cell wider than the grid is narrowed to it and seated at zero`() {
        assertEquals(3, LauncherCellSeating.seatSpanW(spanW = 7, columns = 3))
        assertEquals(0, LauncherCellSeating.seatColumn(colIndex = 2, spanW = 7, columns = 3))
    }

    @Test
    fun `a negative column is floored at zero`() {
        assertEquals(0, LauncherCellSeating.seatColumn(colIndex = -4, spanW = 2, columns = 5))
    }

    @Test
    fun `an empty span is widened to one square`() {
        // A zero-width rectangle intersects nothing, so the table would report its square free forever.
        assertEquals(1, LauncherCellSeating.seatSpanW(spanW = 0, columns = 5))
        assertEquals(4, LauncherCellSeating.seatColumn(colIndex = 4, spanW = 0, columns = 5))
    }

    @Test
    fun `an unmeasured grid behaves as a single column`() {
        assertEquals(1, LauncherCellSeating.seatSpanW(spanW = 3, columns = 0))
        assertEquals(0, LauncherCellSeating.seatColumn(colIndex = 3, spanW = 3, columns = 0))
    }

    @Test
    fun `a narrower grid moves the overflowing head cell under its neighbour and pushes the sections`() {
        // The reported desktop: search and weather side by side on four columns, then drawn on three.
        val search = cell(id = 1, row = 2, col = 0, spanW = 2)
        val weather = cell(id = 2, row = 2, col = 2, spanW = 2)
        val header = cell(id = 3, row = 3, col = 0, spanW = 2, kind = LauncherCellKind.SECTION)
        val shortcut = cell(id = 4, row = 3, col = 2, spanW = 1)

        val moved = LauncherCellSeating.reflowUnsectioned(listOf(search, weather, header, shortcut), columns = 3)

        assertEquals(
            listOf(weather.copy(rowIndex = 3, colIndex = 0), header.copy(rowIndex = 4), shortcut.copy(rowIndex = 4)),
            moved,
        )
    }

    @Test
    fun `a head that fits the grid is not touched`() {
        val search = cell(id = 1, row = 0, col = 0, spanW = 2)
        val weather = cell(id = 2, row = 0, col = 2, spanW = 2)

        assertEquals(emptyList<LauncherCell>(), LauncherCellSeating.reflowUnsectioned(listOf(search, weather), 4))
    }

    @Test
    fun `a cell wider than the grid keeps its stored width and row`() {
        val clock = cell(id = 1, row = 0, col = 0, spanW = 4)

        assertEquals(emptyList<LauncherCell>(), LauncherCellSeating.reflowUnsectioned(listOf(clock), columns = 3))
    }

    @Test
    fun `seatUnsectioned reflows on narrow grids and restores originals when width returns`() {
        val clock = cell(id = 1, row = 0, col = 0, spanW = 3).copy(spanH = 2)
        val search = cell(id = 2, row = 0, col = 3, spanW = 2)
        val weather = cell(id = 3, row = 1, col = 3, spanW = 2)
        val header = cell(id = 4, row = 2, col = 0, spanW = 2, kind = LauncherCellKind.SECTION)
        val original = listOf(clock, search, weather, header)

        val at3 = LauncherCellSeating.seatUnsectioned(original, columns = 3)
        val at4 = LauncherCellSeating.seatUnsectioned(original, columns = 4)
        val backAt5 = LauncherCellSeating.seatUnsectioned(original, columns = 5)

        assertEquals(2, at3.first { it.id == search.id }.rowIndex)
        assertEquals(0, at3.first { it.id == search.id }.colIndex)
        assertEquals(3, at3.first { it.id == weather.id }.rowIndex)
        assertEquals(4, at3.first { it.id == header.id }.rowIndex)
        assertEquals(2, at4.first { it.id == search.id }.rowIndex)
        assertEquals(2, at4.first { it.id == weather.id }.rowIndex)
        assertEquals(3, at4.first { it.id == header.id }.rowIndex)
        assertEquals(original, backAt5)
    }

    private fun cell(
        id: Long,
        row: Int,
        col: Int,
        spanW: Int,
        kind: LauncherCellKind = LauncherCellKind.GADGET,
    ) = LauncherCell(
        id = id,
        orientation = LauncherOrientation.PORTRAIT,
        rowIndex = row,
        colIndex = col,
        spanW = spanW,
        spanH = 1,
        kind = kind,
        target = "target$id",
        labelOverride = null,
        addedAt = 0L,
    )
}
