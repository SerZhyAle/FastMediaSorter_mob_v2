package com.sza.fastmediasorter.ui.launcher.helpers

import android.content.ClipData
import android.view.DragEvent
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.core.view.isVisible
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.google.android.material.snackbar.Snackbar
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.model.launcher.LauncherCellKind
import com.sza.fastmediasorter.domain.model.launcher.LauncherCellUi
import com.sza.fastmediasorter.ui.launcher.LauncherHomeViewModel
import com.sza.fastmediasorter.ui.launcher.grid.LauncherDesktopLayout
import com.sza.fastmediasorter.ui.launcher.grid.LauncherGridGeometry
import com.sza.fastmediasorter.utils.collectOnLifecycle
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * S0404: owns the desktop's edit mode - the drag-to-move gesture, the edit-mode affordances on the
 * taskbar, and the one-shot orientation hint. Keeps the activity thin (Rule 3): no placement logic lives
 * here, only the mapping from a gesture to an intent. The placement itself - overlap rejection and the
 * equal-footprint trade - is the repository's, reached through [LauncherHomeViewModel.moveCell].
 *
 * NOT `ItemTouchHelper`: that is RecyclerView-only, and the desktop is a 2D `ViewGroup` (ADR-9). Drag is
 * a plain [View.OnDragListener] on the container plus [View.startDragAndDrop] on a cell; the drop target
 * is arithmetic via [LauncherDesktopLayout.cellAt], not adapter bookkeeping.
 *
 * @param addCellButton the slotless-add affordance (S1209). Owned here rather than by the activity's own
 *   edit-mode collector so that both taskbar buttons appear and disappear from one place and cannot
 *   drift apart.
 * @param actions the screen's own entry points - opening a picker or a dialog is the activity's job, and
 *   this manager holds no `FragmentManager` and must not grow one.
 */
class LauncherEditModeManager(
    private val lifecycleOwner: LifecycleOwner,
    private val desktop: LauncherDesktopLayout,
    private val doneButton: View,
    private val addCellButton: View,
    private val snackbarAnchor: View,
    private val viewModel: LauncherHomeViewModel,
    private val activeScreenIndex: () -> Int,
    private val actions: LauncherDesktopActions,
    private val snackbarAnchorView: View? = null,
) {

    fun attach() {
        desktop.setOnDragListener(dragListener)
        // S1466: the gesture opens the quick menu; entering edit mode is now one of its items (ADR-1).
        // The listener sits on the container, so a press that lands on a cell or an interactive gadget is
        // consumed by that child first and never reaches here. While edit mode is already on, the gesture
        // stays the silent no-op it has been since S1090.
        // S2397: the locked desktop no longer stays silent - it answers with a toast, so the gesture is
        // handled and must not fall through to a second responder after the answer is already on screen.
        desktop.setOnLongClickListener {
            if (viewModel.desktopLocked.value) {
                viewModel.onLockedDesktopLongPress()
                return@setOnLongClickListener true
            }
            if (viewModel.editMode.value) return@setOnLongClickListener false
            showQuickMenu()
            true
        }
        // S1466: a popup anchored to the desktop must not survive the window it hangs on - leaving it up
        // across a stop is the classic WindowLeaked, and home is left constantly.
        lifecycleOwner.lifecycle.addObserver(
            object : DefaultLifecycleObserver {
                override fun onStop(owner: LifecycleOwner) {
                    quickMenu?.dismiss()
                    quickMenu = null
                    dismissUndoSnackbar()
                    viewModel.discardPendingRemovedCell()
                }
            },
        )
        doneButton.setOnClickListener { viewModel.setEditMode(false) }
        addCellButton.setOnClickListener {
            actions.addItem()
        }
        // Both affordances exist only while editing; the desktop stays clean otherwise.
        lifecycleOwner.collectOnLifecycle(viewModel.editMode) { editing ->
            doneButton.isVisible = editing
            addCellButton.isVisible = editing
        }
    }

    /**
     * S1466: built per gesture and dropped on dismiss, so no popup outlives the desktop that anchored it.
     * "Add an item" carries the pressed square; a press the grid cannot name falls back to the first free
     * position, which is exactly what the taskbar "+" does and never leaves the item unplaced.
     *
     * S2033: the square is read in drawn coordinates and named in stored ones. This gesture works outside
     * edit mode, where the desktop is rendered with its sections actually folded, so the row under the
     * finger is short by the height of every collapsed section above it until it is translated back.
     */
    private fun showQuickMenu() {
        val screenIndex = activeScreenIndex()
        val cells = viewModel.cells.value.filter { it.cell.screenIndex == screenIndex }
        val slot = desktop.slotAt(desktop.lastPressX, desktop.lastPressY)?.let {
            // S2317: one derivation with the render path - the folded targets are read off the same cell
            // list the projection runs against, so the two directions cannot disagree about a fold.
            LauncherGridGeometry.storedSlotFor(
                slot = it,
                cells = cells,
                collapsedSections = viewModel.sections.collapsedTargetsFor(cells),
                columns = desktop.columns,
            )
        }
        // Each gesture builds a fresh menu, so the popup's own replace-on-show guard never sees the
        // previous instance - closing it here is what keeps two modal windows off the desktop.
        quickMenu?.dismiss()
        quickMenu = LauncherDesktopQuickMenu(
            onAddItem = {
                if (slot == null) actions.addItem() else actions.addItemAtSlot(slot.row, slot.col)
            },
            onEditDesktop = { viewModel.setEditMode(true) },
            onWallpaper = actions.wallpaper,
            onLauncherSettings = actions.launcherSettings,
            onLockChanges = { viewModel.setDesktopLocked(true) },
        ).also {
            it.show(desktop, desktop.lastPressX.toInt(), desktop.lastPressY.toInt())
        }
    }

    /** Called by the binder when a cell is long-pressed in edit mode: lift it into a drag. */
    fun startCellDrag(cellView: View, cellUi: LauncherCellUi) {
        val id = cellUi.cell.id
        val clip = ClipData.newPlainText(DRAG_LABEL, id.toString())
        // localState carries the id in-process, so the drop needs no ClipData parsing.
        cellView.startDragAndDrop(clip, View.DragShadowBuilder(cellView), id, 0)
    }

    /**
     * First rotation while the desktop holds at least one user cell shows the one-shot hint that the two
     * orientations are arranged separately (risk 6). Independent of edit mode - the surprise is the same
     * either way. The "shown" flag is persisted through settings, so it survives a process kill.
     *
     * S1680: the flag is awaited rather than read from a `StateFlow` value. This is a decision compared
     * against a stored value, not a render, so S1535's rule applies - a seed would answer `false` for the
     * ~100 ms before DataStore has read, and a rotation inside that window re-showed a dismissed hint.
     */
    fun onOrientationChanged() {
        // S1466: rotation re-derives the column count, so the square under the menu is no longer the one it
        // was opened for. The screen survives rotation in place (no recreate), so nothing else closes it.
        quickMenu?.dismiss()
        quickMenu = null
        lifecycleOwner.lifecycleScope.launch {
            val alreadyShown = viewModel.rotationHintShown.first()
            if (!alreadyShown && viewModel.cells.value.isNotEmpty()) {
                viewModel.markRotationHintShown()
                Snackbar.make(snackbarAnchor, R.string.launcher_edit_rotation_hint, Snackbar.LENGTH_LONG).show()
            }
        }
    }

    private var quickMenu: LauncherDesktopQuickMenu? = null

    private var undoSnackbar: Snackbar? = null
    private var undoSnackbarCallback: Snackbar.Callback? = null

    /** S5320: shows a dismissible Undo bar above the taskbar after removing a desktop cell. */
    fun showCellRemovedUndo(label: String?, columns: () -> Int) {
        val context = snackbarAnchor.context
        val message = if (!label.isNullOrBlank()) {
            context.getString(R.string.launcher_edit_cell_removed, label)
        } else {
            context.getString(R.string.launcher_edit_cell_removed_generic)
        }
        dismissUndoSnackbar()
        val callback = object : Snackbar.Callback() {
            override fun onDismissed(transientBottomBar: Snackbar?, event: Int) {
                if (undoSnackbar === transientBottomBar) {
                    undoSnackbar = null
                    undoSnackbarCallback = null
                }
                if (event != DISMISS_EVENT_ACTION) {
                    viewModel.discardPendingRemovedCell()
                }
            }
        }
        val bar = Snackbar.make(snackbarAnchor, message, Snackbar.LENGTH_LONG)
            .setAction(R.string.undo) { viewModel.undoLastRemovedCell(columns()) }
            .addCallback(callback)
        if (snackbarAnchorView?.isVisible == true) {
            bar.anchorView = snackbarAnchorView
        }
        undoSnackbarCallback = callback
        undoSnackbar = bar
        bar.show()
    }

    private fun dismissUndoSnackbar() {
        val current = undoSnackbar ?: return
        undoSnackbarCallback?.let { current.removeCallback(it) }
        undoSnackbarCallback = null
        undoSnackbar = null
        current.dismiss()
    }

    private val dragListener = View.OnDragListener { _, event ->
        when (event.action) {
            // S1209: only DROP used to be handled, so nothing moved the desktop during a gesture and a
            // row past the bottom edge stayed unreachable for the whole drag (strategic §1).
            DragEvent.ACTION_DRAG_LOCATION -> {
                updateAutoScroll(event.y)
                updateEdgePaging(event.x)
                true
            }
            DragEvent.ACTION_DROP -> {
                stopAutoScroll()
                stopEdgePaging()
                val id = event.localState as? Long ?: return@OnDragListener false
                val target = desktop.cellAt(event.x, event.y)
                val screenIndex = activeScreenIndex()
                val dragged = viewModel.cells.value.firstOrNull { it.cell.id == id }?.cell
                // S3205: S3204's row relocation works inside one screen only; a section carried to
                // another screen travels as a whole block through the cross-screen move.
                val sameScreenSection = dragged?.kind == LauncherCellKind.SECTION && dragged.screenIndex == screenIndex
                if (sameScreenSection) {
                    viewModel.moveSectionBlock(id, target.row)
                } else {
                    viewModel.moveCell(id, target.row, target.col, desktop.columns, targetScreenIndex = screenIndex)
                }
                true
            }
            // ENDED fires even when the drag was cancelled or released outside the container, so it is
            // the one edge guaranteed to arrive - without it a scroll could outlive the gesture.
            DragEvent.ACTION_DRAG_ENDED -> {
                stopAutoScroll()
                stopEdgePaging()
                true
            }
            // Every other drag event must be accepted, or the framework stops routing DROP to us.
            else -> true
        }
    }

    /**
     * S1209: signed pixels the viewport travels per frame while the drag point sits in an edge band,
     * 0 when it does not. Negative pulls the desktop up. Main thread only - both the drag callback that
     * writes it and the frame callback that reads it run there.
     */
    private var autoScrollStepPx = 0

    private val autoScroller = object : Runnable {
        override fun run() {
            val viewport = desktop.parent as? View
            val step = autoScrollStepPx
            // The detached case is the leak guard: ACTION_DRAG_ENDED tears this loop down for every drag
            // that started, but a window destroyed before that event reaches us would leave a callback
            // re-posting itself on the main-thread choreographer, holding this manager and the whole
            // view tree behind it. Refusing to re-post is enough - there is no later drag on a dead view.
            // Written as one guard rather than three early returns: they would cross detekt's ReturnCount
            // limit, the same way they did in LauncherHomeViewModel.run.
            if (viewport == null || step == 0 || !desktop.isAttachedToWindow) return
            val before = viewport.scrollY
            viewport.scrollBy(0, step)
            // The scroll container clamps inside scrollTo, so a step past either end lands on the end
            // rather than overscrolling. An unchanged offset therefore means nothing is left that way,
            // and the loop stops instead of burning a frame callback for the rest of the gesture.
            if (viewport.scrollY == before) stopAutoScroll() else desktop.postOnAnimation(this)
        }
    }

    /**
     * [desktopY] is relative to the desktop, which is taller than the viewport, so the band is measured
     * against the viewport-relative position instead. The step grows with how deep the point sits inside
     * the band - a shallow hover creeps, a deep one moves - because a constant speed makes the target
     * row impossible to stop on (strategic §7).
     */
    private fun updateAutoScroll(desktopY: Float) {
        val viewport = desktop.parent as? View
        val band = desktop.resources.getDimensionPixelSize(R.dimen.launcher_drag_autoscroll_band)
        if (viewport == null || viewport.height <= 0 || band <= 0) {
            stopAutoScroll()
            return
        }
        val viewportY = desktopY - viewport.scrollY
        val depthPx = when {
            viewportY < band -> viewportY - band
            viewportY > viewport.height - band -> viewportY - (viewport.height - band)
            else -> 0f
        }
        val step = (depthPx * AUTOSCROLL_DEPTH_FACTOR).roundToInt()
        if (step == 0) {
            stopAutoScroll()
            return
        }
        val wasIdle = autoScrollStepPx == 0
        autoScrollStepPx = step
        if (wasIdle) {
            desktop.postOnAnimation(autoScroller)
        }
    }

    private fun stopAutoScroll() {
        autoScrollStepPx = 0
        desktop.removeCallbacks(autoScroller)
    }

    /**
     * S3205: -1 while the drag point holds the left paging band, +1 the right one, 0 otherwise. Main thread
     * only, like [autoScrollStepPx].
     */
    private var edgePagingDirection = NO_EDGE

    private val edgePager = object : Runnable {
        override fun run() {
            val direction = edgePagingDirection
            // Same leak guard as the auto-scroller: a delayed page turn must not act on a dead view tree.
            if (direction == NO_EDGE || !desktop.isAttachedToWindow || !canPage(direction)) return
            if (direction < NO_EDGE) actions.pagePrevious() else actions.pageNext()
            desktop.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            // A finger still held in the band keeps turning pages, one dwell per screen.
            if (canPage(direction)) desktop.postDelayed(this, EDGE_PAGING_DWELL_MS)
        }
    }

    /**
     * The dwell is what separates a page turn from a drag that merely passes the outermost column on its
     * way to a drop there (strategic §2 goal 2). Vertical auto-scroll wins in the corners, where both
     * bands overlap: a turn fired while the desktop is scrolling would land the row under the finger on
     * another screen. An edge with no screen behind it arms nothing (strategic §2 goal 5).
     */
    private fun updateEdgePaging(desktopX: Float) {
        val band = desktop.resources.getDimensionPixelSize(R.dimen.launcher_drag_edge_paging_band)
        val width = desktop.width
        val direction = when {
            autoScrollStepPx != 0 || band <= 0 || width <= 0 -> NO_EDGE
            desktopX < band -> BACKWARD
            desktopX > width - band -> FORWARD
            else -> NO_EDGE
        }.takeIf { canPage(it) } ?: NO_EDGE
        if (direction == edgePagingDirection) return
        stopEdgePaging()
        edgePagingDirection = direction
        if (direction != NO_EDGE) desktop.postDelayed(edgePager, EDGE_PAGING_DWELL_MS)
    }

    private fun canPage(direction: Int): Boolean =
        direction != NO_EDGE && activeScreenIndex() + direction in 0 until actions.screenCount()

    private fun stopEdgePaging() {
        edgePagingDirection = NO_EDGE
        desktop.removeCallbacks(edgePager)
    }

    private companion object {
        const val DRAG_LABEL = "launcher_cell"

        const val NO_EDGE = 0
        const val BACKWARD = -1
        const val FORWARD = 1

        /** Owner's range is 500-600 ms (strategic §3.3); the middle keeps both ends of it honest. */
        const val EDGE_PAGING_DWELL_MS = 550L

        /**
         * Share of the depth inside the band covered per frame. At the deep edge of a 48dp band that is
         * roughly three cells a second at xxhdpi: enough to cross a screen while a finger is held still,
         * slow enough that the row under the shadow can still be read.
         */
        const val AUTOSCROLL_DEPTH_FACTOR = 0.12f
    }
}
