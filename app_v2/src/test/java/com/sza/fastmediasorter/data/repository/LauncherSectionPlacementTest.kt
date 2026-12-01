package com.sza.fastmediasorter.data.repository

import com.sza.fastmediasorter.data.local.db.LauncherCellEntity
import com.sza.fastmediasorter.domain.model.launcher.LauncherCell
import com.sza.fastmediasorter.domain.model.launcher.LauncherCellKind
import com.sza.fastmediasorter.domain.model.launcher.LauncherCellPlacement
import com.sza.fastmediasorter.domain.model.launcher.LauncherOrientation
import com.sza.fastmediasorter.domain.model.launcher.LauncherSectionMembership
import com.sza.fastmediasorter.testing.InMemoryRoomRule
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * S4973: placing a new section header at a tapped row must push non-duplicate occupants down instead
 * of silently refusing, while exact duplicate headers on the same row stay refused.
 *
 * Separate from [LauncherDesktopRepositoryImplTest] because that suite sits at the LargeClass ceiling.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LauncherSectionPlacementTest {

    @get:Rule
    val dbRule = InMemoryRoomRule { RuntimeEnvironment.getApplication() }

    private val repository by lazy {
        LauncherDesktopRepositoryImpl(
            db = dbRule.db,
            cellDao = dbRule.db.launcherCellDao(),
            stateDao = dbRule.db.launcherStateDao(),
        )
    }

    @Test
    fun `adding a new section on a row with shortcuts pushes the shortcuts down`() = runTest {
        val shortcutA = add(shortcut(row = 2, col = 0, target = "app:a"))!!
        val shortcutB = add(shortcut(row = 2, col = 1, target = "app:b"))!!

        val placed = repository.addCell(
            section(row = 2, col = 2, target = "sec:user_1"),
            columns = COLUMNS,
        )

        val headerId = placed.idOrNull
        assertNotNull("a new section on a row with shortcuts must be placed", headerId)
        val header = storedCell(headerId!!)!!
        assertEquals(2, header.rowIndex)
        assertEquals(0, header.colIndex)
        assertEquals(LauncherSectionMembership.HEADER_SPAN_W, header.spanW)
        assertEquals("prior shortcuts move one row down", 3, storedCell(shortcutA)?.rowIndex)
        assertEquals("prior shortcuts move one row down", 3, storedCell(shortcutB)?.rowIndex)
        assertNoOverlap()
    }

    @Test
    fun `adding a distinct section on a row carrying another section pushes the prior section down`() = runTest {
        val existingHeader = add(section(row = 1, col = 0, target = "sec:widgets"))!!
        val existingChild = add(shortcut(row = 1, col = 2, target = "app:a"))!!

        val placed = repository.addCell(
            section(row = 1, col = 3, target = "sec:user_2"),
            columns = COLUMNS,
        )

        val newHeaderId = placed.idOrNull
        assertNotNull("a distinct section must push the prior section down", newHeaderId)
        assertEquals(1, storedCell(newHeaderId!!)?.rowIndex)
        assertEquals(0, storedCell(newHeaderId)?.colIndex)
        assertEquals(2, storedCell(existingHeader)?.rowIndex)
        assertEquals(2, storedCell(existingChild)?.rowIndex)
        assertNoOverlap()
    }

    @Test
    fun `adding a new section on a row covered by a tall gadget pushes the gadget below it`() = runTest {
        val gadgetId = add(gadget(row = 0, col = 0, spanW = 2, spanH = 2, target = "gadget:clock"))!!

        val placed = repository.addCell(
            section(row = 1, col = 2, target = "sec:user_3"),
            columns = COLUMNS,
        )

        val headerId = placed.idOrNull
        assertNotNull("a new section must push a straddling gadget down", headerId)
        assertEquals(1, storedCell(headerId!!)?.rowIndex)
        assertEquals(0, storedCell(headerId)?.colIndex)
        assertEquals("the straddling gadget moves below the new section", 2, storedCell(gadgetId)?.rowIndex)
        assertNoOverlap()
    }

    @Test
    fun `adding an exact duplicate section header on the same row is refused`() = runTest {
        val first = add(section(row = 0, col = 0, target = "sec:app_functions"))
        assertNotNull(first)

        val duplicate = repository.addCell(
            section(row = 0, col = 2, target = "sec:app_functions"),
            columns = COLUMNS,
        )

        assertEquals(LauncherCellPlacement.Refused, duplicate)
        assertEquals(0, storedCell(first!!)?.rowIndex)
    }

    private suspend fun add(cell: LauncherCell): Long? =
        repository.addCell(cell, columns = COLUMNS).idOrNull

    private suspend fun storedCell(id: Long) = dbRule.db.launcherCellDao().getById(id)

    private fun shortcut(row: Int, col: Int, target: String) = LauncherCell(
        id = 0,
        orientation = LauncherOrientation.PORTRAIT,
        rowIndex = row,
        colIndex = col,
        spanW = 1,
        spanH = 1,
        kind = LauncherCellKind.SHORTCUT,
        target = target,
        labelOverride = null,
        addedAt = 0L,
    )

    private fun gadget(row: Int, col: Int, spanW: Int, spanH: Int, target: String) =
        shortcut(row, col, target).copy(spanW = spanW, spanH = spanH, kind = LauncherCellKind.GADGET)

    private fun section(row: Int, col: Int, target: String) =
        shortcut(row, col, target).copy(
            spanW = LauncherSectionMembership.HEADER_SPAN_W,
            kind = LauncherCellKind.SECTION,
        )

    private suspend fun assertNoOverlap() {
        val cells = dbRule.db.launcherCellDao().getAllCellsSync()
        cells
            .flatMapIndexed { index, first -> cells.drop(index + 1).map { first to it } }
            .filter { (first, second) ->
                first.orientation == second.orientation && first.screenIndex == second.screenIndex
            }
            .forEach { (first, second) ->
                assertFalse(
                    "cells ${first.id} and ${second.id} share a square",
                    meets(first, second),
                )
            }
    }

    private fun meets(first: LauncherCellEntity, second: LauncherCellEntity): Boolean {
        val rowsMeet = first.rowIndex < second.rowIndex + second.spanH &&
            second.rowIndex < first.rowIndex + first.spanH
        val colsMeet = first.colIndex < second.colIndex + second.spanW &&
            second.colIndex < first.colIndex + first.spanW
        return rowsMeet && colsMeet
    }

    private companion object {
        const val COLUMNS = 4
    }
}
