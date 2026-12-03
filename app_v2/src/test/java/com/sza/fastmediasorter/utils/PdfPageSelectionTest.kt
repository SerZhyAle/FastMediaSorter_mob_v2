package com.sza.fastmediasorter.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PdfPageSelectionTest {

    @Test
    fun `ranges and single pages become ordered distinct indexes`() {
        assertEquals(listOf(0, 1, 2, 4), PdfPageSelection.parse("5, 1-3, 2", pageCount = 10))
        assertEquals(listOf(9), PdfPageSelection.parse(" 10 ", pageCount = 10))
        assertEquals(listOf(1, 2), PdfPageSelection.parse("2 - 3", pageCount = 10))
    }

    @Test
    fun `anything that names no page is rejected whole`() {
        listOf("", "0", "11", "3-1", "1,", "1;2", "a", "1-", "2-99999999999").forEach { input ->
            assertNull(input, PdfPageSelection.parse(input, pageCount = 10))
        }
    }
}
