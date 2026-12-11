package com.sza.fastmediasorter.ui.browse.managers

import android.view.KeyEvent
import android.view.View
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [KeyboardNavigationManager] focus stepping, empty-list safety (S3067),
 * and TV D-pad toolbar passthrough / grid edge exits.
 */
class KeyboardNavigationManagerTest {

    private val recyclerView = mockk<RecyclerView>(relaxed = true)
    private val callbacks = mockk<KeyboardNavigationManager.KeyboardNavigationCallbacks>(relaxed = true)

    private fun manager(): KeyboardNavigationManager {
        every { recyclerView.layoutManager } returns mockk<LinearLayoutManager>(relaxed = true)
        return KeyboardNavigationManager(recyclerView, callbacks)
    }

    private fun gridManager(spanCount: Int = 2): KeyboardNavigationManager {
        val gridLm = mockk<GridLayoutManager>(relaxed = true)
        every { gridLm.spanCount } returns spanCount
        every { recyclerView.layoutManager } returns gridLm
        return KeyboardNavigationManager(recyclerView, callbacks)
    }

    private fun downKeyEvent(keyCode: Int): KeyEvent = mockk(relaxed = true) {
        every { action } returns KeyEvent.ACTION_DOWN
        every { metaState } returns 0
        every { this@mockk.keyCode } returns keyCode
    }

    @Test
    fun nextFile_onEmptyList_doesNotThrowOrScroll() {
        every { callbacks.getMediaFilesCount() } returns 0
        every { callbacks.getCurrentFocusPosition() } returns 0

        manager().dispatchCommandId("navigation.next_file")

        verify(exactly = 0) { recyclerView.scrollToPosition(any()) }
    }

    @Test
    fun nextFile_onNonEmptyList_scrollsToNextPosition() {
        every { callbacks.getMediaFilesCount() } returns 5
        every { callbacks.getCurrentFocusPosition() } returns 1

        manager().dispatchCommandId("navigation.next_file")

        verify { recyclerView.scrollToPosition(2) }
    }

    @Test
    fun dpadDown_whenRecyclerNotFocused_returnsFalseAndDoesNotScroll() {
        every { recyclerView.hasFocus() } returns false
        every { callbacks.getMediaFilesCount() } returns 10
        every { callbacks.getCurrentFocusPosition() } returns 0

        val handled = gridManager(spanCount = 2).handleKeyDown(
            KeyEvent.KEYCODE_DPAD_DOWN,
            downKeyEvent(KeyEvent.KEYCODE_DPAD_DOWN),
        )

        assertFalse(handled)
        verify(exactly = 0) { recyclerView.scrollToPosition(any()) }
    }

    @Test
    fun dpadUp_onFirstGridRow_returnsFalseForToolbarExit() {
        every { recyclerView.hasFocus() } returns true
        every { callbacks.getMediaFilesCount() } returns 10
        every { callbacks.getCurrentFocusPosition() } returns 1

        val handled = gridManager(spanCount = 2).handleKeyDown(
            KeyEvent.KEYCODE_DPAD_UP,
            downKeyEvent(KeyEvent.KEYCODE_DPAD_UP),
        )

        assertFalse(handled)
        verify(exactly = 0) { recyclerView.scrollToPosition(any()) }
    }

    @Test
    fun dpadDown_onFirstGridRowWithFocus_movesBySpanCountAndFocusesSynchronously() {
        val targetItemView = mockk<View>(relaxed = true)
        // itemView is a final Java field, which mockk cannot stub; a real holder carries the mock view.
        val targetHolder = object : RecyclerView.ViewHolder(targetItemView) {}
        every { recyclerView.hasFocus() } returns true
        every { recyclerView.findViewHolderForAdapterPosition(2) } returns targetHolder
        every { callbacks.getMediaFilesCount() } returns 10
        every { callbacks.getCurrentFocusPosition() } returns 0

        val handled = gridManager(spanCount = 2).handleKeyDown(
            KeyEvent.KEYCODE_DPAD_DOWN,
            downKeyEvent(KeyEvent.KEYCODE_DPAD_DOWN),
        )

        assertTrue(handled)
        verify { recyclerView.scrollToPosition(2) }
        verify { targetItemView.requestFocus() }
    }

    @Test
    fun dpadRight_inGridModeWithFocus_movesOneCardForward() {
        every { recyclerView.hasFocus() } returns true
        every { callbacks.getMediaFilesCount() } returns 10
        every { callbacks.getCurrentFocusPosition() } returns 0

        val handled = gridManager(spanCount = 2).handleKeyDown(
            KeyEvent.KEYCODE_DPAD_RIGHT,
            downKeyEvent(KeyEvent.KEYCODE_DPAD_RIGHT),
        )

        assertTrue(handled)
        verify { recyclerView.scrollToPosition(1) }
    }

    @Test
    fun dpadDown_onLastGridRow_returnsFalse() {
        every { recyclerView.hasFocus() } returns true
        every { callbacks.getMediaFilesCount() } returns 5
        every { callbacks.getCurrentFocusPosition() } returns 4

        val handled = gridManager(spanCount = 2).handleKeyDown(
            KeyEvent.KEYCODE_DPAD_DOWN,
            downKeyEvent(KeyEvent.KEYCODE_DPAD_DOWN),
        )

        assertFalse(handled)
        verify(exactly = 0) { recyclerView.scrollToPosition(any()) }
    }
}
