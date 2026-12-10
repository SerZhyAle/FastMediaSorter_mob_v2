package com.sza.fastmediasorter.domain.usecase

import org.junit.Assert.assertEquals
import org.junit.Test

class BuildBatchRenameNamesUseCaseTest {

    private val buildNames = BuildBatchRenameNamesUseCase()

    private fun file(name: String) = BuildBatchRenameNamesUseCase.Source(name, isDirectory = false)

    private fun folder(name: String) = BuildBatchRenameNamesUseCase.Source(name, isDirectory = true)

    @Test
    fun `blank pattern keeps the original names`() {
        assertEquals(listOf("a.jpg", "b.png"), buildNames("  ", listOf(file("a.jpg"), file("b.png"))))
    }

    @Test
    fun `name token builds a prefix and a suffix and keeps the extension`() {
        assertEquals(listOf("trip_a_old.jpg"), buildNames("trip_{name}_old", listOf(file("a.jpg"))))
    }

    @Test
    fun `counter follows the list order and pads to the number of letters`() {
        assertEquals(
            listOf("Trip 001.jpg", "Trip 002.png"),
            buildNames("Trip {nnn}", listOf(file("b.jpg"), file("a.png")))
        )
    }

    @Test
    fun `pattern without a token gets a counter`() {
        assertEquals(listOf("Trip_1.jpg", "Trip_2.jpg"), buildNames("Trip", listOf(file("a.jpg"), file("b.jpg"))))
    }

    @Test
    fun `folder name and hidden file are not split on the dot`() {
        assertEquals(
            listOf("v1.2_x", ".nomedia_x"),
            buildNames("{name}_x", listOf(folder("v1.2"), file(".nomedia")))
        )
    }
}
