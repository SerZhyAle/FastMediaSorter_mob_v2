package com.sza.fastmediasorter.ui.settings

import android.view.FocusFinder
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import com.sza.fastmediasorter.ui.common.input.FocusDirection
import com.sza.fastmediasorter.ui.common.input.InputAction
import com.sza.fastmediasorter.ui.common.input.UiSurface
import com.sza.fastmediasorter.util.KeyboardShortcutHandler

/**
 * Keyboard handler for [SettingsActivity].
 * Translates semantic [InputAction]s from [KeyboardShortcutHandler] into settings-surface
 * callbacks; legacy tab-switching via Page Up/Down and focus traversal via arrows are
 * handled through the same action path.
 */
class SettingsKeyboardNavigationManager(
    private val callback: Callback,
) {

    interface Callback {
        fun switchTab(delta: Int)
        fun tabCount(): Int
        fun currentTab(): Int
        fun openSearchOverlay()
        fun closeSearchOverlay()
        fun isSearchVisible(): Boolean
        fun isTextEditorFocused(): Boolean
        fun clearFocusedTextEditor(): Boolean
        fun navigateBack()
        fun showHelp()
        fun activateFocused(): Boolean
        fun moveFocus(direction: FocusDirection)

        /** Delivers [event] to the focused text field alone; true when the field used it. */
        fun sendToTextEditor(event: KeyEvent): Boolean

        /** [direction] is one of the `View.FOCUS_*` constants. */
        fun moveFocusWithinPage(direction: Int)
    }

    private val shortcutHandler = KeyboardShortcutHandler(
        surface = UiSurface.SETTINGS,
        dispatcher = KeyboardShortcutHandler.ActionDispatcher { action -> dispatchAction(action) },
    )

    /** Returns true if the event was consumed. */
    fun handleKeyDown(keyCode: Int, event: KeyEvent?): Boolean = when {
        event == null -> false
        callback.isTextEditorFocused() -> keyCode == KeyEvent.KEYCODE_ESCAPE && cancelFromEditor()
        else -> shortcutHandler.handleKeyEvent(keyCode, event)
    }

    /**
     * Keys a focused text field keeps, so that no parent sees them: the pager's RecyclerView turns to its
     * first or last tab on a Home or End the field leaves unused. Call before the window dispatches [event].
     */
    fun dispatchTextEditorKey(event: KeyEvent): Boolean {
        if (!callback.isTextEditorFocused()) return false
        return when (event.keyCode) {
            KeyEvent.KEYCODE_MOVE_HOME,
            KeyEvent.KEYCODE_MOVE_END,
            KeyEvent.KEYCODE_PAGE_UP,
            KeyEvent.KEYCODE_PAGE_DOWN -> {
                callback.sendToTextEditor(event)
                true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> dispatchSideArrow(event, View.FOCUS_LEFT)
            KeyEvent.KEYCODE_DPAD_RIGHT -> dispatchSideArrow(event, View.FOCUS_RIGHT)
            else -> false
        }
    }

    // At the text's edge the arrow still reaches a field beside this one, but never another tab.
    private fun dispatchSideArrow(event: KeyEvent, direction: Int): Boolean {
        if (!callback.sendToTextEditor(event) && event.action == KeyEvent.ACTION_DOWN) {
            callback.moveFocusWithinPage(direction)
        }
        return true
    }

    // The search field holds focus whenever its overlay is open, so clearing focus first would make
    // cancel cost two presses.
    private fun cancelFromEditor(): Boolean {
        if (!callback.isSearchVisible()) return callback.clearFocusedTextEditor()
        callback.closeSearchOverlay()
        return true
    }

    private fun dispatchAction(action: InputAction): Boolean = when (action) {
        InputAction.ShowHelp -> { callback.showHelp(); true }
        InputAction.ExitSurface -> {
            if (callback.isSearchVisible()) callback.closeSearchOverlay()
            else callback.navigateBack()
            true
        }
        InputAction.SearchRequested -> { callback.openSearchOverlay(); true }
        InputAction.OpenCurrent -> callback.activateFocused()
        is InputAction.MoveFocus -> {
            when (action.direction) {
                FocusDirection.LEFT -> {
                    val cur = callback.currentTab()
                    if (cur > 0) callback.switchTab(-1)
                    true
                }
                FocusDirection.RIGHT -> {
                    val cur = callback.currentTab()
                    if (cur < callback.tabCount() - 1) callback.switchTab(+1)
                    true
                }
                else -> { callback.moveFocus(action.direction); true }
            }
        }
        is InputAction.PageJump -> {
            if (action.deltaPages < 0) {
                val cur = callback.currentTab()
                if (cur > 0) callback.switchTab(-1)
            } else {
                val cur = callback.currentTab()
                if (cur < callback.tabCount() - 1) callback.switchTab(+1)
            }
            true
        }
        else -> false
    }
}

/** A focus search that stops at the page of [pager] holding [focused], so it can never turn the pager. */
fun focusNeighbourWithinPage(focused: View, direction: Int, pager: View) {
    var scope = focused.parent as? ViewGroup
    var next: View? = null
    while (scope != null && next == null) {
        next = FocusFinder.getInstance().findNextFocus(scope, focused, direction)
        // A page's parent is the pager's own list, whose parent is the pager.
        scope = if (scope.parent?.parent === pager) null else scope.parent as? ViewGroup
    }
    next?.requestFocus()
}
