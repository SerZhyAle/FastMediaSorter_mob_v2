package com.sza.fastmediasorter.wear.ui.common

import org.junit.Assert.assertEquals
import org.junit.Test

class WearViewportAnchorTest {

    private val rows = listOf(
        listOf(item("s:device"), item("s:battery", "s:memory")),
        listOf(item("s:storage")),
        listOf(item("f:storage/free"), item("f:storage/total")),
    )

    @Test
    fun `row keys follow the items in order`() {
        assertEquals(listOf("s:device", "s:battery", "s:memory"), rowAnchorKeys(rows[0]))
    }

    @Test
    fun `a key held by a single item row is found`() {
        assertEquals(1, findAnchorRow(rows.map(::rowAnchorKeys), "s:storage"))
    }

    @Test
    fun `a key inside a multi key item is found`() {
        assertEquals(0, findAnchorRow(rows.map(::rowAnchorKeys), "s:memory"))
    }

    @Test
    fun `a packed field is found in its shared row`() {
        assertEquals(2, findAnchorRow(rows.map(::rowAnchorKeys), "f:storage/total"))
    }

    @Test
    fun `an unknown key restores nothing`() {
        assertEquals(-1, findAnchorRow(rows.map(::rowAnchorKeys), "s:retired"))
    }

    private fun item(vararg keys: String) = WearSettingsItem(fullWidth = false, keys = keys.toList()) {}
}
