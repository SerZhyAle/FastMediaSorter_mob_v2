package com.sza.fastmediasorter.ui.launcher.helpers

import com.sza.fastmediasorter.domain.model.launcher.LauncherCell
import com.sza.fastmediasorter.domain.model.launcher.LauncherCellKind
import com.sza.fastmediasorter.domain.model.launcher.LauncherCellUi
import com.sza.fastmediasorter.domain.model.launcher.LauncherOrientation
import com.sza.fastmediasorter.ui.launcher.grid.LauncherGridGeometry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * S4492: the desktop's columns divide the viewport beside the taskbar, so the count must come from that
 * width. The S25 FE case: a 411dp window, a side taskbar leaving a 290dp viewport, density factor 1.5.
 */
class LauncherDesktopViewportWidthTest {

    @Test
    fun `a measured viewport answers with its own width minus padding`() {
        val width = LauncherDesktopGeometryManager.viewportContentWidthDp(
            screenWidthDp = 411,
            measuredOuterWidthPx = 600,
            chromeWidthDp = 0f,
            paddingPx = 20,
            density = 2f,
        )
        assertEquals(290f, width, DELTA)
    }

    @Test
    fun `without a measurement the last chrome comes off the window width`() {
        val width = LauncherDesktopGeometryManager.viewportContentWidthDp(
            screenWidthDp = 411,
            measuredOuterWidthPx = null,
            chromeWidthDp = 111f,
            paddingPx = 0,
            density = 2f,
        )
        assertEquals(300f, width, DELTA)
    }

    @Test
    fun `a side taskbar viewport gets cells of the promised size`() {
        val width = LauncherDesktopGeometryManager.viewportContentWidthDp(
            screenWidthDp = 411,
            measuredOuterWidthPx = 290,
            chromeWidthDp = 0f,
            paddingPx = 0,
            density = 1f,
        )
        val columns = LauncherGridGeometry.columns(availableWidthDp = width, densityFactor = 1.5f)
        assertEquals(4, columns)
    }

    @Test
    fun `chrome wider than the window never yields a negative width`() {
        val width = LauncherDesktopGeometryManager.viewportContentWidthDp(
            screenWidthDp = 100,
            measuredOuterWidthPx = null,
            chromeWidthDp = 150f,
            paddingPx = 8,
            density = 1f,
        )
        assertEquals(0f, width, DELTA)
    }

    @Test
    fun `viewportContentHeightDp subtracts vertical padding and returns zero when unmeasured`() {
        assertEquals(
            0f,
            LauncherDesktopGeometryManager.viewportContentHeightDp(null, verticalPaddingPx = 0, density = 2f),
            DELTA,
        )
        assertEquals(
            700f,
            LauncherDesktopGeometryManager.viewportContentHeightDp(
                measuredOuterHeightPx = 1440,
                verticalPaddingPx = 40,
                density = 2f,
            ),
            DELTA,
        )
    }

    @Test
    fun `wholeRowsForViewportDp counts only complete rows fitting inside the viewport`() {
        assertEquals(0, LauncherGridGeometry.wholeRowsForViewportDp(0f, 64f))
        assertEquals(10, LauncherGridGeometry.wholeRowsForViewportDp(690f, 64f))
        assertEquals(1, LauncherGridGeometry.wholeRowsForViewportDp(30f, 64f))
    }

    @Test
    fun `wholeRowBottomPaddingPx snaps non-editing viewport to complete grid rows`() {
        assertEquals(
            S21_REMAINDER_PX,
            LauncherDesktopGeometryManager.wholeRowBottomPaddingPx(S21_VIEWPORT_HEIGHT_PX, S21_CELL_SIZE_PX),
        )
        assertEquals(
            0,
            LauncherDesktopGeometryManager.wholeRowBottomPaddingPx(S21_EXACT_EIGHT_ROWS_PX, S21_CELL_SIZE_PX),
        )
        assertEquals(0, LauncherDesktopGeometryManager.wholeRowBottomPaddingPx(SHORT_VIEWPORT_PX, S21_CELL_SIZE_PX))
        assertEquals(0, LauncherDesktopGeometryManager.wholeRowBottomPaddingPx(0, S21_CELL_SIZE_PX))
    }

    @Test
    fun `isMeasuredForConfigurationAndEdge requires loaded settings and matching taskbar edge`() {
        assertFalse(
            LauncherDesktopGeometryManager.isMeasuredForConfigurationAndEdge(
                measuredScreenWidthDp = 411,
                measuredScreenHeightDp = 891,
                currentScreenWidthDp = 411,
                currentScreenHeightDp = 891,
                measuredOuterWidthPx = 800,
                measuredOuterHeightPx = 1600,
                appliedTaskbarEdge = LauncherTaskbarEdge.BOTTOM,
                measuredAtTaskbarEdge = LauncherTaskbarEdge.BOTTOM,
                expectedTaskbarEdge = null,
            ),
        )
        assertFalse(
            LauncherDesktopGeometryManager.isMeasuredForConfigurationAndEdge(
                measuredScreenWidthDp = 411,
                measuredScreenHeightDp = 891,
                currentScreenWidthDp = 411,
                currentScreenHeightDp = 891,
                measuredOuterWidthPx = 800,
                measuredOuterHeightPx = 1600,
                appliedTaskbarEdge = LauncherTaskbarEdge.BOTTOM,
                measuredAtTaskbarEdge = LauncherTaskbarEdge.LEFT,
                expectedTaskbarEdge = LauncherTaskbarEdge.BOTTOM,
            ),
        )
        assertFalse(
            LauncherDesktopGeometryManager.isMeasuredForConfigurationAndEdge(
                measuredScreenWidthDp = 891,
                measuredScreenHeightDp = 411,
                currentScreenWidthDp = 891,
                currentScreenHeightDp = 411,
                measuredOuterWidthPx = 1600,
                measuredOuterHeightPx = 800,
                appliedTaskbarEdge = LauncherTaskbarEdge.LEFT,
                measuredAtTaskbarEdge = null,
                expectedTaskbarEdge = LauncherTaskbarEdge.LEFT,
            ),
        )
        assertTrue(
            LauncherDesktopGeometryManager.isMeasuredForConfigurationAndEdge(
                measuredScreenWidthDp = 891,
                measuredScreenHeightDp = 411,
                currentScreenWidthDp = 891,
                currentScreenHeightDp = 411,
                measuredOuterWidthPx = 1600,
                measuredOuterHeightPx = 800,
                appliedTaskbarEdge = LauncherTaskbarEdge.LEFT,
                measuredAtTaskbarEdge = LauncherTaskbarEdge.LEFT,
                expectedTaskbarEdge = LauncherTaskbarEdge.LEFT,
            ),
        )
    }

    @Test
    fun `isMeasuredAtTaskbarRows requires the stored rows both rendered and measured`() {
        val geometry = LauncherDesktopGeometryManager
        assertFalse(geometry.isMeasuredAtTaskbarRows(renderedRows = 1, measuredAtRows = 1, expectedRows = null))
        assertFalse(geometry.isMeasuredAtTaskbarRows(renderedRows = 1, measuredAtRows = 1, expectedRows = 2))
        assertFalse(geometry.isMeasuredAtTaskbarRows(renderedRows = 2, measuredAtRows = 1, expectedRows = 2))
        assertTrue(geometry.isMeasuredAtTaskbarRows(renderedRows = 2, measuredAtRows = 2, expectedRows = 2))
    }

    @Test
    fun `renderPlan seats overflowing head cells at draw time and restores them when width returns`() {
        val clock = cellUi(row = 0, col = 0, spanW = 3, spanH = 2, kind = LauncherCellKind.GADGET, target = "clock")
        val search = cellUi(row = 0, col = 3, spanW = 2, kind = LauncherCellKind.GADGET, target = "search")
        val weather = cellUi(row = 1, col = 3, spanW = 2, kind = LauncherCellKind.GADGET, target = "weather")
        val header = cellUi(row = 2, col = 0, spanW = 2, kind = LauncherCellKind.SECTION, target = "sec:res")
        val cells = listOf(clock, search, weather, header)

        val narrow3 = LauncherGridGeometry.renderPlan(cells, emptySet(), columns = 3)
            .associateBy { it.item.cell.target }
        val narrow4 = LauncherGridGeometry.renderPlan(cells, emptySet(), columns = 4)
            .associateBy { it.item.cell.target }
        val restored5 = LauncherGridGeometry.renderPlan(cells, emptySet(), columns = 5)
            .associateBy { it.item.cell.target }

        assertEquals(2, narrow3["search"]?.renderRow)
        assertEquals(4, narrow3["sec:res"]?.renderRow)
        assertEquals(2, narrow4["search"]?.renderRow)
        assertEquals(3, narrow4["sec:res"]?.renderRow)
        assertEquals(0, restored5["search"]?.renderRow)
        assertEquals(3, restored5["search"]?.renderCol)
        assertEquals(1, restored5["weather"]?.renderRow)
        assertEquals(3, restored5["weather"]?.renderCol)
        assertEquals(2, restored5["sec:res"]?.renderRow)

        val storedSlot = LauncherGridGeometry.storedSlotFor(
            slot = LauncherGridGeometry.Slot(row = 4, col = 1),
            cells = cells,
            collapsedSections = emptySet(),
            columns = 3,
        )
        assertEquals(2, storedSlot.row)
        assertEquals(1, storedSlot.col)
    }

    private fun cellUi(
        row: Int,
        col: Int,
        spanW: Int = 1,
        spanH: Int = 1,
        kind: LauncherCellKind,
        target: String,
    ) = LauncherCellUi(
        cell = LauncherCell(
            id = row * 100L + col,
            orientation = LauncherOrientation.PORTRAIT,
            rowIndex = row,
            colIndex = col,
            spanW = spanW,
            spanH = spanH,
            kind = kind,
            target = target,
            labelOverride = null,
            addedAt = 0L,
        ),
        visual = null,
        modeBadge = null,
    )

    private companion object {
        const val DELTA = 0.01f
        const val S21_VIEWPORT_HEIGHT_PX = 1828
        const val S21_CELL_SIZE_PX = 211
        const val S21_REMAINDER_PX = 140
        const val S21_EXACT_EIGHT_ROWS_PX = 1688
        const val SHORT_VIEWPORT_PX = 150
    }
}
