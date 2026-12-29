package com.sza.fastmediasorter.ui.launcher.helpers

import com.sza.fastmediasorter.domain.model.AppSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LauncherTaskbarEdgeTest {

    @Test
    fun `every stored placement option decodes to its own edge`() {
        val decoded = AppSettings.LAUNCHER_TASKBAR_PLACEMENT_OPTIONS.map { LauncherTaskbarEdge.fromToken(it) }

        assertEquals(LauncherTaskbarEdge.entries.toList(), decoded)
    }

    @Test
    fun `an unknown or missing token degrades to the bottom edge`() {
        assertEquals(LauncherTaskbarEdge.BOTTOM, LauncherTaskbarEdge.fromToken("DIAGONAL"))
        assertEquals(LauncherTaskbarEdge.BOTTOM, LauncherTaskbarEdge.fromToken(null))
    }

    @Test
    fun `only the side edges draw a column`() {
        assertTrue(LauncherTaskbarEdge.LEFT.isVertical)
        assertTrue(LauncherTaskbarEdge.RIGHT.isVertical)
        assertFalse(LauncherTaskbarEdge.TOP.isVertical)
        assertFalse(LauncherTaskbarEdge.BOTTOM.isVertical)
    }

    @Test
    fun `recentsRemainderPadding splits leftover width so partial columns are clipped out`() {
        assertEquals(9 to 10, LauncherTaskbarManager.recentsRemainderPadding(S21_RECENTS_WIDTH_PX, SLOT_WIDTH_PX))
        assertEquals(0 to 0, LauncherTaskbarManager.recentsRemainderPadding(TWO_SLOTS_WIDTH_PX, SLOT_WIDTH_PX))
        assertEquals(0 to 0, LauncherTaskbarManager.recentsRemainderPadding(NARROW_STRIP_PX, SLOT_WIDTH_PX))
        assertEquals(0 to 0, LauncherTaskbarManager.recentsRemainderPadding(0, SLOT_WIDTH_PX))
    }

    private companion object {
        const val S21_RECENTS_WIDTH_PX = 307
        const val SLOT_WIDTH_PX = 144
        const val TWO_SLOTS_WIDTH_PX = 288
        const val NARROW_STRIP_PX = 100
    }
}
