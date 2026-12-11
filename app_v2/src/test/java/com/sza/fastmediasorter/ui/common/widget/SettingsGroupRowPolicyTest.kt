package com.sza.fastmediasorter.ui.common.widget

import com.sza.fastmediasorter.ui.common.widget.SettingsGroupRowPolicy.Cell
import com.sza.fastmediasorter.ui.common.widget.SettingsGroupRowPolicy.FULL_WIDTH
import org.junit.Assert.assertEquals
import org.junit.Test

class SettingsGroupRowPolicyTest {

    @Test
    fun `collapsed cards fill rows left to right`() {
        val rows = SettingsGroupRowPolicy.arrange(listOf(false, false, false), columns = 2)

        assertEquals(listOf(listOf(Cell(0, 0), Cell(1, 1)), listOf(Cell(2, 0))), rows)
    }

    @Test
    fun `an open right column card takes its own row and neighbours keep their columns`() {
        val rows = SettingsGroupRowPolicy.arrange(listOf(false, true, false, false), columns = 2)

        assertEquals(
            listOf(
                listOf(Cell(0, 0)),
                listOf(Cell(1, FULL_WIDTH)),
                listOf(Cell(2, 0), Cell(3, 1)),
            ),
            rows,
        )
    }

    @Test
    fun `an open left column card leaves the next card in the right column`() {
        val rows = SettingsGroupRowPolicy.arrange(listOf(true, false, false), columns = 2)

        assertEquals(listOf(listOf(Cell(0, FULL_WIDTH)), listOf(Cell(1, 1)), listOf(Cell(2, 0))), rows)
    }

    @Test
    fun `a single column gives every card its own row`() {
        val rows = SettingsGroupRowPolicy.arrange(listOf(false, false), columns = 1)

        assertEquals(listOf(listOf(Cell(0, 0)), listOf(Cell(1, 0))), rows)
    }
}
