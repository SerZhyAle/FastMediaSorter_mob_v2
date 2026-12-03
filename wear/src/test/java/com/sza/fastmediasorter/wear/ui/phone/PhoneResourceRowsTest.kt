package com.sza.fastmediasorter.wear.ui.phone

import com.sza.fastmediasorter.wear.domain.model.WearPhoneResourceItem
import org.junit.Assert.assertEquals
import org.junit.Test

private const val GRID_COLUMNS = 2

/** S5146: a locked source breaks the grid into a row of its own without moving any entry. */
class PhoneResourceRowsTest {

    @Test
    fun `a locked source takes a grid row of its own without reordering the list`() {
        val items = listOf(
            entry("a"),
            entry("b"),
            entry("c"),
            entry("locked", isPinProtected = true),
            entry("d")
        )

        val rows = phoneEntryRows(items, GRID_COLUMNS)

        assertEquals(
            listOf(listOf("a", "b"), listOf("c"), listOf("locked"), listOf("d")),
            rows.names()
        )
    }

    @Test
    fun `a list without locked sources fills the grid in order`() {
        val items = listOf(entry("a"), entry("b"), entry("c"))

        val rows = phoneEntryRows(items, GRID_COLUMNS)

        assertEquals(listOf(listOf("a", "b"), listOf("c")), rows.names())
    }

    private fun entry(name: String, isPinProtected: Boolean? = null) = WearPhoneResourceItem(
        token = name,
        name = name,
        isDirectory = true,
        isPinProtected = isPinProtected
    )

    private fun List<List<WearPhoneResourceItem>>.names(): List<List<String>> =
        map { row -> row.map { it.name } }
}
