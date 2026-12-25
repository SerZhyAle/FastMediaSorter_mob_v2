package com.sza.fastmediasorter.ui.browse.managers

import android.view.KeyEvent
import android.view.View
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.sza.fastmediasorter.ui.common.input.FocusDirection
import com.sza.fastmediasorter.ui.common.input.InputAction
import com.sza.fastmediasorter.ui.common.input.UiSurface
import com.sza.fastmediasorter.util.KeyboardShortcutHandler
import timber.log.Timber

/**
 * Keyboard adapter for BrowseActivity. Converts raw [KeyEvent]s via the shared
 * [KeyboardShortcutHandler] to semantic [InputAction]s and forwards them to
 * [KeyboardNavigationCallbacks]. No raw key-code branching lives here.
 */
class KeyboardNavigationManager(
    private val recyclerView: RecyclerView,
    private val callbacks: KeyboardNavigationCallbacks,
) {

    interface KeyboardNavigationCallbacks {
        fun getCurrentFocusPosition(): Int
        fun getMediaFilesCount(): Int
        fun getSelectedFilesCount(): Int
        fun toggleCurrentItemSelection(position: Int)
        fun playCurrentOrSelected(position: Int)
        fun onBackPressed()
        fun showDeleteConfirmation()
        fun showCopyDialog()
        fun showMoveDialog()
        fun showRenameDialog()
        fun selectAllFiles()
        fun clearSelection()
        fun refreshFiles()
        fun navigateUp()
        fun showCreateFolderDialog()
        fun showCreateTextNoteDialog()
        fun showCreateDrawingDialog()
        fun showHelp()
        fun showContextMenu()
        fun extendSelectionUp()
        fun extendSelectionDown()
        fun undoLastOperation()
        /** Reshuffle and immediately start playback; no-op for non-media libraries. */
        fun playRandomFiles()
    }

    private val shortcutHandler = KeyboardShortcutHandler(
        surface = UiSurface.BROWSE,
        dispatcher = KeyboardShortcutHandler.ActionDispatcher { action ->
            dispatchAction(action, requireRecyclerFocus = true)
        },
    )

    internal fun dispatchCommandId(commandId: String): Boolean = when (commandId) {
        "sorting.delete"            -> dispatchAction(InputAction.DeleteSelection)
        "sorting.copy"              -> dispatchAction(InputAction.CopySelection)
        "sorting.move"              -> dispatchAction(InputAction.MoveSelection)
        "sorting.rename"            -> dispatchAction(InputAction.RenameSelection)
        "sorting.create_text_note"  -> dispatchAction(InputAction.CreateTextNote)
        "sorting.create_drawing"    -> dispatchAction(InputAction.CreateDrawing)
        "navigation.next_file"      -> dispatchAction(InputAction.MoveFocus(FocusDirection.DOWN))
        "navigation.previous_file"  -> dispatchAction(InputAction.MoveFocus(FocusDirection.UP))
        else                        -> false
    }

    fun handleKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (event != null && shortcutHandler.handleKeyEvent(keyCode, event)) return true
        return false
    }

    /**
     * Space is a platform confirm key: a focused row clicks itself open with it, so the activity's
     * onKeyDown fallback never sees it. It has to be claimed before the row does, on both edges.
     */
    fun handleSelectionKey(event: KeyEvent, focused: View?): Boolean {
        val onRow = focused != null && recyclerView.findContainingItemView(focused) === focused
        if (!onRow || event.keyCode != KeyEvent.KEYCODE_SPACE || !event.hasNoModifiers()) return false
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) handleKeyDown(event.keyCode, event)
        return true
    }

    private fun dispatchAction(
        action: InputAction,
        requireRecyclerFocus: Boolean = false,
    ): Boolean {
        val pos = callbacks.getCurrentFocusPosition()
        return when (action) {
            InputAction.ShowHelp -> { callbacks.showHelp(); true }
            InputAction.ExitSurface -> { callbacks.onBackPressed(); true }
            InputAction.BackOneLevel -> { callbacks.navigateUp(); true }
            InputAction.OpenCurrent -> { callbacks.playCurrentOrSelected(pos); true }
            InputAction.RefreshCurrent -> { callbacks.refreshFiles(); true }
            InputAction.ShowContextMenu -> { callbacks.showContextMenu(); true }
            InputAction.PlayRandomCurrent -> { callbacks.playRandomFiles(); true }
            is InputAction.MoveFocus -> handleMoveFocus(action.direction, requireRecyclerFocus)
            is InputAction.PageJump -> { scrollPage(action.deltaPages); true }
            else -> dispatchSelectionOrFileOp(action, pos)
        }
    }

    private fun dispatchSelectionOrFileOp(action: InputAction, pos: Int): Boolean =
        dispatchFileOp(action) ?: dispatchSelection(action, pos)

    private fun dispatchFileOp(action: InputAction): Boolean? {
        val hasSelection = callbacks.getSelectedFilesCount() > 0
        return when (action) {
            InputAction.CopySelection -> { if (hasSelection) callbacks.showCopyDialog(); true }
            InputAction.MoveSelection -> { if (hasSelection) callbacks.showMoveDialog(); true }
            InputAction.RenameSelection -> { if (hasSelection) callbacks.showRenameDialog(); true }
            InputAction.DeleteSelection -> { if (hasSelection) callbacks.showDeleteConfirmation(); true }
            InputAction.CreateFolder -> { callbacks.showCreateFolderDialog(); true }
            InputAction.CreateTextNote -> { callbacks.showCreateTextNoteDialog(); true }
            InputAction.CreateDrawing -> { callbacks.showCreateDrawingDialog(); true }
            else -> null
        }
    }

    private fun dispatchSelection(action: InputAction, pos: Int): Boolean = when (action) {
        InputAction.SelectAll -> { callbacks.selectAllFiles(); true }
        InputAction.ClearSelection -> { callbacks.clearSelection(); true }
        InputAction.ToggleSelection -> { callbacks.toggleCurrentItemSelection(pos); true }
        InputAction.RangeExtendUp -> { callbacks.extendSelectionUp(); true }
        InputAction.RangeExtendDown -> { callbacks.extendSelectionDown(); true }
        InputAction.UndoRequested -> { callbacks.undoLastOperation(); true }
        InputAction.RedoRequested -> false
        else -> false
    }

    // ── focus movement ────────────────────────────────────────────────────────

    private fun handleMoveFocus(
        direction: FocusDirection,
        requireRecyclerFocus: Boolean,
    ): Boolean {
        // When focus is outside the file list (e.g. on the top toolbar), let Android's native
        // focus traversal handle D-pad arrows so DOWN from Back lands on row 0 instead of jumping
        // to 0 + spanCount, and LEFT/RIGHT move between toolbar buttons.
        if (requireRecyclerFocus && isDirectional(direction) && !recyclerView.hasFocus()) {
            return false
        }
        val pos = callbacks.getCurrentFocusPosition()
        val lm = recyclerView.layoutManager
        return when (direction) {
            FocusDirection.UP -> movePosition(pos, lm, vertical = -1, allowEdgeExit = requireRecyclerFocus)
            FocusDirection.DOWN -> movePosition(pos, lm, vertical = +1, allowEdgeExit = requireRecyclerFocus)
            FocusDirection.LEFT -> movePosition(pos, lm, horizontal = -1, allowEdgeExit = false)
            FocusDirection.RIGHT -> movePosition(pos, lm, horizontal = +1, allowEdgeExit = false)
            FocusDirection.FIRST -> { scrollToPosition(0); true }
            FocusDirection.LAST -> { scrollToPosition(callbacks.getMediaFilesCount() - 1); true }
            FocusDirection.NEXT, FocusDirection.PREVIOUS -> false
        }
    }

    private fun isDirectional(direction: FocusDirection): Boolean = when (direction) {
        FocusDirection.UP,
        FocusDirection.DOWN,
        FocusDirection.LEFT,
        FocusDirection.RIGHT -> true
        else -> false
    }

    private fun movePosition(
        current: Int,
        lm: RecyclerView.LayoutManager?,
        vertical: Int = 0,
        horizontal: Int = 0,
        allowEdgeExit: Boolean = false,
    ): Boolean {
        val count = callbacks.getMediaFilesCount()
        // coerceIn(0, count - 1) throws on an empty range; an empty folder must ignore arrow keys.
        val target = if (count <= 0) {
            NO_MOVE_SENTINEL
        } else {
            resolveTargetPosition(current, count, lm, vertical, horizontal, allowEdgeExit)
        }
        return when {
            target == EDGE_EXIT_SENTINEL -> false
            target >= 0 -> { scrollToPosition(target); true }
            else -> true
        }
    }

    private fun resolveTargetPosition(
        current: Int,
        count: Int,
        lm: RecyclerView.LayoutManager?,
        vertical: Int,
        horizontal: Int,
        allowEdgeExit: Boolean,
    ): Int = when {
        vertical != 0 && lm is GridLayoutManager -> resolveVerticalGridTarget(
            current = current,
            count = count,
            spanCount = lm.spanCount.coerceAtLeast(1),
            vertical = vertical,
            allowEdgeExit = allowEdgeExit,
        )
        vertical != 0 -> resolveVerticalLinearTarget(current, count, vertical, allowEdgeExit)
        horizontal != 0 && lm is GridLayoutManager -> (current + horizontal).coerceIn(0, count - 1)
        else -> NO_MOVE_SENTINEL
    }

    private fun resolveVerticalGridTarget(
        current: Int,
        count: Int,
        spanCount: Int,
        vertical: Int,
        allowEdgeExit: Boolean,
    ): Int {
        val exitsTop = allowEdgeExit && vertical < 0 && current < spanCount
        val exitsBottom = allowEdgeExit && vertical > 0 && current / spanCount >= (count - 1) / spanCount
        return if (exitsTop || exitsBottom) {
            EDGE_EXIT_SENTINEL
        } else {
            (current + vertical * spanCount).coerceIn(0, count - 1)
        }
    }

    private fun resolveVerticalLinearTarget(
        current: Int,
        count: Int,
        vertical: Int,
        allowEdgeExit: Boolean,
    ): Int {
        val exitsTop = allowEdgeExit && vertical < 0 && current <= 0
        val exitsBottom = allowEdgeExit && vertical > 0 && current >= count - 1
        return if (exitsTop || exitsBottom) {
            EDGE_EXIT_SENTINEL
        } else {
            (current + vertical).coerceIn(0, count - 1)
        }
    }

    private companion object {
        const val NO_MOVE_SENTINEL = -1
        const val EDGE_EXIT_SENTINEL = -2
    }

    private fun scrollPage(deltaPages: Int) {
        val lm = recyclerView.layoutManager as? LinearLayoutManager ?: return
        val first = lm.findFirstVisibleItemPosition()
        val last = lm.findLastVisibleItemPosition()
        val page = (last - first).coerceAtLeast(1)
        val target = if (deltaPages > 0) {
            (last + page).coerceAtMost(callbacks.getMediaFilesCount() - 1)
        } else {
            (first - page).coerceAtLeast(0)
        }
        scrollToPosition(target)
        Timber.v("KeyboardNavigationManager: page=%+d target=%d", deltaPages, target)
    }

    private fun scrollToPosition(position: Int) {
        if (position < 0) return
        recyclerView.scrollToPosition(position)
        val attached = recyclerView.findViewHolderForAdapterPosition(position)?.itemView
        if (attached != null) {
            // Focus synchronously when the target ViewHolder is already laid out so rapid D-pad
            // presses read the updated focusedChild immediately instead of reusing the prior row.
            attached.requestFocus()
        } else {
            recyclerView.post {
                recyclerView.findViewHolderForAdapterPosition(position)?.itemView?.requestFocus()
            }
        }
    }
}

internal fun BrowseManagerInitializer.handleSelectionKey(event: KeyEvent, focused: View?): Boolean =
    keyboardNavigationManager.handleSelectionKey(event, focused)
