package com.sza.fastmediasorter.ui.launcher.helpers

import com.sza.fastmediasorter.ui.launcher.grid.LauncherGridGeometry
import org.junit.Assert.assertEquals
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

    private companion object {
        const val DELTA = 0.01f
        const val S21_VIEWPORT_HEIGHT_PX = 1828
        const val S21_CELL_SIZE_PX = 211
        const val S21_REMAINDER_PX = 140
        const val S21_EXACT_EIGHT_ROWS_PX = 1688
        const val SHORT_VIEWPORT_PX = 150
    }
}
