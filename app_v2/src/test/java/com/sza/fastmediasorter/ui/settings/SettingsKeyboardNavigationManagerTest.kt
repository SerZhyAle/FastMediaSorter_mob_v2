package com.sza.fastmediasorter.ui.settings

import android.view.KeyEvent
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsKeyboardNavigationManagerTest {

    private val callback = mockk<SettingsKeyboardNavigationManager.Callback>(relaxed = true)
    private lateinit var manager: SettingsKeyboardNavigationManager

    @Before
    fun setUp() {
        every { callback.tabCount() } returns 4
        every { callback.currentTab() } returns 0
        every { callback.isSearchVisible() } returns false
        every { callback.isTextEditorFocused() } returns false
        every { callback.clearFocusedTextEditor() } returns false
        manager = SettingsKeyboardNavigationManager(callback)
    }

    @Test
    fun `escape clears focused editor before navigateBack`() {
        every { callback.isTextEditorFocused() } returns true
        every { callback.clearFocusedTextEditor() } returns true

        val consumed = manager.handleKeyDown(
            KeyEvent.KEYCODE_ESCAPE,
            KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ESCAPE),
        )

        assertTrue(consumed)
        verify(exactly = 1) { callback.clearFocusedTextEditor() }
        verify(exactly = 0) { callback.navigateBack() }
    }

    @Test
    fun `one escape closes the search overlay from its focused field`() {
        every { callback.isTextEditorFocused() } returns true
        every { callback.isSearchVisible() } returns true

        val consumed = manager.handleKeyDown(
            KeyEvent.KEYCODE_ESCAPE,
            KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ESCAPE),
        )

        assertTrue(consumed)
        verify(exactly = 1) { callback.closeSearchOverlay() }
        verify(exactly = 0) { callback.clearFocusedTextEditor() }
        verify(exactly = 0) { callback.navigateBack() }
    }

    @Test
    fun `focused editor bypasses shortcut layer for ctrl f`() {
        every { callback.isTextEditorFocused() } returns true

        val event = KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_F, 0, KeyEvent.META_CTRL_ON)
        val consumed = manager.handleKeyDown(KeyEvent.KEYCODE_F, event)

        assertFalse(consumed)
        verify(exactly = 0) { callback.openSearchOverlay() }
    }

    @Test
    fun `enter uses callback activation result`() {
        every { callback.activateFocused() } returns true

        val consumed = manager.handleKeyDown(
            KeyEvent.KEYCODE_ENTER,
            KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER),
        )

        assertTrue(consumed)
        verify(exactly = 1) { callback.activateFocused() }
    }

    @Test
    fun `end stays with the focused editor even when it leaves the key unused`() {
        every { callback.isTextEditorFocused() } returns true
        every { callback.sendToTextEditor(any()) } returns false

        val consumed = manager.dispatchTextEditorKey(
            KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MOVE_END),
        )

        assertTrue(consumed)
        verify(exactly = 1) { callback.sendToTextEditor(any()) }
        verify(exactly = 0) { callback.moveFocusWithinPage(any()) }
    }

    @Test
    fun `side arrow at the text edge moves within the page`() {
        every { callback.isTextEditorFocused() } returns true
        every { callback.sendToTextEditor(any()) } returns false

        val consumed = manager.dispatchTextEditorKey(
            KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT),
        )

        assertTrue(consumed)
        verify(exactly = 1) { callback.moveFocusWithinPage(any()) }
    }

    @Test
    fun `end is left to the window when no editor has focus`() {
        val consumed = manager.dispatchTextEditorKey(
            KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MOVE_END),
        )

        assertFalse(consumed)
        verify(exactly = 0) { callback.sendToTextEditor(any()) }
    }

    @Test
    fun `enter stays unconsumed when nothing activates`() {
        every { callback.activateFocused() } returns false

        val consumed = manager.handleKeyDown(
            KeyEvent.KEYCODE_ENTER,
            KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER),
        )

        assertFalse(consumed)
        verify(exactly = 1) { callback.activateFocused() }
    }
}
