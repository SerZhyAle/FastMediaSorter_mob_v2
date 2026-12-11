package com.sza.fastmediasorter.ui.browse.managers

import android.app.Activity
import androidx.core.view.isVisible
import androidx.core.view.updatePaddingRelative
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.ui.browse.MediaFileAdapter
import com.sza.fastmediasorter.ui.common.widget.ActionBarView
import timber.log.Timber

/**
 * Manages scroll button (FAB) visibility and safe RecyclerView notification for BrowseActivity.
 *
 * Extracted from BrowseActivity (Wave 1.5 decomposition - IV.1).
 *
 * S3249: the four controls became two floating [ActionBarView] strips - the backward pair anchored
 * to the top of the list, the forward pair to its bottom - so a strip is hidden alongside its own
 * actions and stops reserving space no visible control needs.
 */
class BrowseScrollButtonManager(
    private val activity: Activity,
    private val recyclerView: RecyclerView,
    private val adapter: MediaFileAdapter,
    private val barScrollTop: ActionBarView,
    private val barScrollBottom: ActionBarView
) {

    /** Mid-scroll notifies queued for the SCROLL_STATE_IDLE drain, coalesced onto one listener. */
    private val pendingIdleDispatches = mutableListOf<() -> Unit>()

    /**
     * Update scroll buttons visibility based on file count and current scroll position.
     * All four buttons are hidden when all items fit on screen.
     * When shown, scroll-to-top/page-up are hidden at the top,
     * and scroll-to-bottom/page-down are hidden at the bottom.
     */
    fun updateScrollButtonsVisibility(fileCount: Int) {
        val layoutManager = recyclerView.layoutManager
        val firstVisible = when (layoutManager) {
            is LinearLayoutManager -> layoutManager.findFirstVisibleItemPosition()
            else -> RecyclerView.NO_POSITION
        }
        val lastVisible = when (layoutManager) {
            is LinearLayoutManager -> layoutManager.findLastVisibleItemPosition()
            else -> RecyclerView.NO_POSITION
        }
        val itemCount = layoutManager?.itemCount ?: 0

        val allVisible = firstVisible == RecyclerView.NO_POSITION ||
            (firstVisible <= 0 && lastVisible != RecyclerView.NO_POSITION && lastVisible >= itemCount - 1)
        val atTop = fileCount == 0 || allVisible || firstVisible <= 0
        val atBottom = fileCount == 0 || allVisible || lastVisible >= itemCount - 1

        applyStripState(barScrollTop, R.id.actionBrowseScrollToTop, R.id.actionBrowsePageUp, !atTop)
        applyStripState(barScrollBottom, R.id.actionBrowsePageDown, R.id.actionBrowseScrollToBottom, !atBottom)
        applyListGutter(barScrollTop.isVisible || barScrollBottom.isVisible)
    }

    /**
     * The strips float over the list's end edge, which is where each row keeps its star and overflow
     * buttons. A scrollable list always shows at least one strip, so the gutter does not flicker while
     * scrolling; a list that fits on screen shows none and keeps its full width.
     */
    private fun applyListGutter(stripVisible: Boolean) {
        val resources = activity.resources
        val target = if (stripVisible) {
            resources.getDimensionPixelSize(R.dimen.browse_scroll_button_size) +
                resources.getDimensionPixelSize(R.dimen.browse_scroll_strip_margin_end) +
                resources.getDimensionPixelSize(R.dimen.margin_small)
        } else {
            0
        }
        if (recyclerView.paddingEnd != target) {
            recyclerView.updatePaddingRelative(end = target)
        }
    }

    private fun applyStripState(bar: ActionBarView, firstAction: Int, secondAction: Int, visible: Boolean) {
        bar.setActionVisible(firstAction, visible)
        bar.setActionVisible(secondAction, visible)
        bar.isVisible = visible
    }

    /**
     * Safely call notifyItemRangeChanged, deferring if RecyclerView is busy.
     */
    fun notifyItemRangeChangedSafely(start: Int, count: Int, payload: Any, source: String) {
        if (start < 0 || count <= 0) {
            Timber.w("$source: skipped notifyItemRangeChanged with invalid range start=$start, count=$count")
            return
        }
        dispatchWhenIdle(start, count, payload, source, attempt = 0)
    }

    /**
     * S3282: the deferred branch posted once and then notified unconditionally. A post landing
     * inside the next layout pass reaches RecyclerViewDataObserver.assertNotInLayoutOrScroll, and a
     * notify issued mid-fling leaves a pending adapter op for the layout step to reorder. The busy
     * state is re-read on every attempt instead, and the notify waits for an idle frame.
     *
     * S5269: the retry used post(), which re-runs inside the same frame, so the five-attempt budget
     * burned in a couple of milliseconds and the notify was dropped while a fling still had hundreds
     * of milliseconds to run. The layout-computing retry now rides postOnAnimation() (one attempt
     * per animation frame), and a notify that arrives mid-scroll is coalesced onto the scroll-idle
     * listener instead of consuming attempts, so a scroll can never exhaust the frame budget.
     */
    private fun dispatchWhenIdle(start: Int, count: Int, payload: Any, source: String, attempt: Int) {
        if (activity.isDestroyed || activity.isFinishing) {
            Timber.w("$source: Activity destroyed/finishing, skipping notifyItemRangeChanged")
            return
        }
        when {
            recyclerView.scrollState != RecyclerView.SCROLL_STATE_IDLE ->
                deferUntilScrollIdle(start, count, payload, source)
            recyclerView.isComputingLayout -> {
                if (attempt >= MAX_DEFER_ATTEMPTS) {
                    Timber.w("$source: RecyclerView still computing layout after $attempt attempts, dropping notify")
                } else {
                    Timber.d("$source: RecyclerView busy, re-posting notify on next frame (attempt ${attempt + 1})")
                    recyclerView.postOnAnimation { dispatchWhenIdle(start, count, payload, source, attempt + 1) }
                }
            }
            else -> notifyRangeNow(start, count, payload, source)
        }
    }

    /**
     * A notify asked for mid-scroll is queued, not counted against the frame budget: the queue
     * drains through [dispatchWhenIdle] the moment the scroll reaches SCROLL_STATE_IDLE, so a long
     * fling can no longer starve the retry loop into dropping thumbnail updates.
     */
    private fun deferUntilScrollIdle(start: Int, count: Int, payload: Any, source: String) {
        if (pendingIdleDispatches.isEmpty()) {
            recyclerView.addOnScrollListener(scrollIdleDrainListener)
        }
        pendingIdleDispatches += { dispatchWhenIdle(start, count, payload, source, attempt = 0) }
        Timber.d("$source: RecyclerView scrolling, deferring notify until idle (${pendingIdleDispatches.size} queued)")
    }

    private val scrollIdleDrainListener = object : RecyclerView.OnScrollListener() {
        override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
            if (newState != RecyclerView.SCROLL_STATE_IDLE) return
            recyclerView.removeOnScrollListener(this)
            val queued = pendingIdleDispatches.toList()
            pendingIdleDispatches.clear()
            queued.forEach { it() }
        }
    }

    private fun notifyRangeNow(start: Int, count: Int, payload: Any, source: String) {
        val itemCount = adapter.itemCount
        val safeCount = minOf(count, itemCount - start)
        if (start >= itemCount || safeCount <= 0) {
            Timber.w("$source: range start=$start count=$count no longer fits itemCount=$itemCount")
        } else {
            Timber.d("$source: notifyItemRangeChanged($start, $safeCount, $payload)")
            adapter.notifyItemRangeChanged(start, safeCount, payload)
        }
    }

    private companion object {
        /** Frames a deferred notify waits for an idle RecyclerView before it is dropped. */
        const val MAX_DEFER_ATTEMPTS = 5
    }
}
