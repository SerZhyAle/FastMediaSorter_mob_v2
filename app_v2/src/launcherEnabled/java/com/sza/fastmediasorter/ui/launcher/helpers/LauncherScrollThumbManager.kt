package com.sza.fastmediasorter.ui.launcher.helpers

import android.annotation.SuppressLint
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.core.view.children
import androidx.core.view.isVisible
import androidx.core.widget.NestedScrollView
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.ui.launcher.grid.LauncherScrollThumbView

/**
 * S1430: keeps the launcher desktop's scroll thumb and its scroll container in step.
 *
 * The thumb owns no position of its own: a scroll feeds it the container's geometry, and a drag on it sets
 * the container's position. Visibility is derived from the content being taller than the viewport, so a
 * desktop that fits on one screen shows nothing.
 */
class LauncherScrollThumbManager(
    private val lifecycleOwner: LifecycleOwner,
    private val scrollView: NestedScrollView,
    private val thumb: LauncherScrollThumbView,
    private val cellSizePx: () -> Int = { 0 },
    private val isSnapEnabled: () -> Boolean = { false },
) : DefaultLifecycleObserver {

    private val layoutListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> syncThumb() }

    private val controlOrigin = IntArray(2)

    private var isPointerDown = false

    private val snapRunnable = Runnable { snapToNearestRow() }

    /** Wire the two together and keep them wired until the host is destroyed. */
    @SuppressLint("ClickableViewAccessibility")
    fun attach() {
        scrollView.setOnScrollChangeListener(
            NestedScrollView.OnScrollChangeListener { _, _, _, _, _ ->
                syncThumb()
                if (isSnapEnabled() && !isPointerDown) {
                    scheduleRowSnap()
                }
            },
        )
        scrollView.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN,
                MotionEvent.ACTION_MOVE -> {
                    isPointerDown = true
                    scrollView.removeCallbacks(snapRunnable)
                }
                MotionEvent.ACTION_UP,
                MotionEvent.ACTION_CANCEL -> {
                    isPointerDown = false
                    if (isSnapEnabled()) {
                        scheduleRowSnap()
                    }
                }
            }
            false
        }
        // Shortcuts are added and removed at run time, so the content height changes without a scroll.
        scrollView.addOnLayoutChangeListener(layoutListener)
        contentView()?.addOnLayoutChangeListener(layoutListener)
        thumb.onScrollRequested = { offset ->
            scrollView.scrollTo(0, offset)
            if (isSnapEnabled() && !isPointerDown) {
                scheduleRowSnap()
            }
        }
        thumb.yieldsTouchAt = { rawX, rawY -> isOverCellControl(rawX.toInt(), rawY.toInt()) }
        lifecycleOwner.lifecycle.addObserver(this)
        syncThumb()
    }

    override fun onDestroy(owner: LifecycleOwner) {
        scrollView.removeCallbacks(snapRunnable)
        scrollView.setOnScrollChangeListener(null as NestedScrollView.OnScrollChangeListener?)
        scrollView.setOnTouchListener(null)
        scrollView.removeOnLayoutChangeListener(layoutListener)
        contentView()?.removeOnLayoutChangeListener(layoutListener)
        thumb.onScrollRequested = null
        thumb.yieldsTouchAt = null
        owner.lifecycle.removeObserver(this)
    }

    private fun scheduleRowSnap() {
        scrollView.removeCallbacks(snapRunnable)
        scrollView.postDelayed(snapRunnable, SNAP_SETTLE_DELAY_MS)
    }

    private fun snapToNearestRow() {
        if (!isSnapEnabled() || isPointerDown) return
        val content = contentView() ?: return
        val viewportHeight = (scrollView.height - scrollView.paddingTop - scrollView.paddingBottom).coerceAtLeast(0)
        val maxScrollY = (content.height - viewportHeight).coerceAtLeast(0)
        val targetY = LauncherDesktopGeometryManager.snapScrollYToRow(
            scrollY = scrollView.scrollY,
            cellSizePx = cellSizePx(),
            maxScrollY = maxScrollY,
        )
        if (targetY != scrollView.scrollY) {
            scrollView.smoothScrollTo(0, targetY)
        }
    }

    private fun contentView(): View? = scrollView.getChildAt(0)

    /**
     * True when a visible edit-mode control of a cell covers the screen point. The remove badge, the resize
     * handle and a section header's actions button sit on the right edge of the last column, under the
     * thumb's wider touch zone; without this the thumb takes the touch and the control never sees it.
     */
    private fun isOverCellControl(rawX: Int, rawY: Int): Boolean {
        val desktop = contentView() as? ViewGroup ?: return false
        return desktop.children.any { cell ->
            CELL_CONTROL_IDS.any { id -> cell.findViewById<View>(id)?.let { coversPoint(it, rawX, rawY) } == true }
        }
    }

    private fun coversPoint(control: View, rawX: Int, rawY: Int): Boolean {
        if (!control.isShown) {
            return false
        }
        control.getLocationOnScreen(controlOrigin)
        return rawX in controlOrigin[0] until controlOrigin[0] + control.width &&
            rawY in controlOrigin[1] until controlOrigin[1] + control.height
    }

    private companion object {
        const val SNAP_SETTLE_DELAY_MS = 120L
        val CELL_CONTROL_IDS = intArrayOf(R.id.cellRemoveBadge, R.id.resizeHandle, R.id.sectionActionsButton)
    }

    private fun syncThumb() {
        val content = contentView() ?: return
        val viewportHeight = (scrollView.height - scrollView.paddingTop - scrollView.paddingBottom).coerceAtLeast(0)
        thumb.onScrollPositionChanged(
            scrollY = scrollView.scrollY,
            contentHeight = content.height,
            viewportHeight = viewportHeight,
        )
        thumb.isVisible = thumb.isScrollable()
    }
}
