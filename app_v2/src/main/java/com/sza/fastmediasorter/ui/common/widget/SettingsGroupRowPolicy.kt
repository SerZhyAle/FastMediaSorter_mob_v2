package com.sza.fastmediasorter.ui.common.widget

/**
 * Arranges a run of settings group cards into the rows of the multi-column grid (S5359).
 *
 * A card's column depends on its position in the run alone, so opening or closing one group never
 * moves another tile sideways or reorders them. An open group takes a whole row at its own place:
 * under a column-by-column split every earlier tile of both columns ended up above it, and the tapped
 * group reappeared below the fold.
 */
internal object SettingsGroupRowPolicy {

    /** [Cell.column] of a card that takes a whole row. */
    const val FULL_WIDTH = -1

    data class Cell(val index: Int, val column: Int)

    /**
     * @param expanded whether each card of the run is open, in on-screen order.
     * @param columns the grid's column count, at least 1.
     */
    fun arrange(expanded: List<Boolean>, columns: Int): List<List<Cell>> {
        val rows = ArrayList<List<Cell>>()
        var row = ArrayList<Cell>()
        expanded.forEachIndexed { index, isExpanded ->
            val column = index % columns.coerceAtLeast(1)
            val rowIsOver = isExpanded || row.lastOrNull()?.let { column <= it.column } == true
            if (rowIsOver && row.isNotEmpty()) {
                rows.add(row)
                row = ArrayList()
            }
            if (isExpanded) {
                rows.add(listOf(Cell(index, FULL_WIDTH)))
            } else {
                row.add(Cell(index, column))
            }
        }
        if (row.isNotEmpty()) rows.add(row)
        return rows
    }
}
