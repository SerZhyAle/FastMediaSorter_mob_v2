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

    @Test
    fun `pinnedRemainderPadding clips only when pinned items overflow the strip`() {
        assertEquals(
            9 to 10,
            LauncherTaskbarManager.pinnedRemainderPadding(
                S21_RECENTS_WIDTH_PX,
                SLOT_WIDTH_PX,
                FOUR_ITEMS,
                SINGLE_TRACK,
            ),
        )
        assertEquals(
            0 to 0,
            LauncherTaskbarManager.pinnedRemainderPadding(S21_RECENTS_WIDTH_PX, SLOT_WIDTH_PX, TWO_ITEMS, SINGLE_TRACK),
        )
        assertEquals(
            0 to 0,
            LauncherTaskbarManager.pinnedRemainderPadding(TWO_SLOTS_WIDTH_PX, SLOT_WIDTH_PX, FOUR_ITEMS, SINGLE_TRACK),
        )
        assertEquals(
            0 to 0,
            LauncherTaskbarManager.pinnedRemainderPadding(S21_RECENTS_WIDTH_PX, SLOT_WIDTH_PX, FOUR_ITEMS, TWO_TRACKS),
        )
        assertEquals(
            9 to 10,
            LauncherTaskbarManager.pinnedRemainderPadding(S21_RECENTS_WIDTH_PX, SLOT_WIDTH_PX, FIVE_ITEMS, TWO_TRACKS),
        )
        assertEquals(
            0 to 0,
            LauncherTaskbarManager.pinnedRemainderPadding(S21_RECENTS_WIDTH_PX, SLOT_WIDTH_PX, NO_ITEMS, SINGLE_TRACK),
        )
        assertEquals(
            0 to 0,
            LauncherTaskbarManager.pinnedRemainderPadding(NARROW_STRIP_PX, SLOT_WIDTH_PX, FOUR_ITEMS, SINGLE_TRACK),
        )
        assertEquals(
            0 to 0,
            LauncherTaskbarManager.pinnedRemainderPadding(0, SLOT_WIDTH_PX, FOUR_ITEMS, SINGLE_TRACK),
        )
        assertEquals(
            0 to 0,
            LauncherTaskbarManager.pinnedRemainderPadding(S21_RECENTS_WIDTH_PX, SLOT_WIDTH_PX, FOUR_ITEMS, NO_TRACKS),
        )
    }

    @Test
    fun `shouldShowRecents hides recents strip when empty or editing or disabled`() {
        assertTrue(LauncherTaskbarManager.shouldShowRecents(settingEnabled = true, editing = false, hasRecents = true))
        assertFalse(
            LauncherTaskbarManager.shouldShowRecents(settingEnabled = true, editing = false, hasRecents = false),
        )
        assertFalse(
            LauncherTaskbarManager.shouldShowRecents(settingEnabled = true, editing = true, hasRecents = true),
        )
        assertFalse(
            LauncherTaskbarManager.shouldShowRecents(settingEnabled = false, editing = false, hasRecents = true),
        )
    }

    private companion object {
        const val S21_RECENTS_WIDTH_PX = 307
        const val SLOT_WIDTH_PX = 144
        const val TWO_SLOTS_WIDTH_PX = 288
        const val NARROW_STRIP_PX = 100
        const val NO_ITEMS = 0
        const val TWO_ITEMS = 2
        const val FOUR_ITEMS = 4
        const val FIVE_ITEMS = 5
        const val NO_TRACKS = 0
        const val SINGLE_TRACK = 1
        const val TWO_TRACKS = 2
    }
}
