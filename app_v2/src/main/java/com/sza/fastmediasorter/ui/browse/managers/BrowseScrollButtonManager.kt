package com.sza.fastmediasorter.ui.browse.managers

import android.app.Activity
import androidx.core.view.doOnNextLayout
import androidx.core.view.isVisible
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

    private var isScrollOverlayActive = false
    private val hideScrollButtonsRunnable = Runnable { hideScrollStrips() }

    /**
     * Update scroll buttons visibility based on file count and current scroll position.
     * Buttons float only while scrolling (auto-hidden when idle) so rows stay clean and
     * unobstructed at rest.
     */
    fun updateScrollButtonsVisibility(fileCount: Int) {
        val layoutManager = recyclerView.layoutManager
        val firstVisible = (layoutManager as? LinearLayoutManager)?.findFirstVisibleItemPosition()
            ?: RecyclerView.NO_POSITION
        val lastVisible = (layoutManager as? LinearLayoutManager)?.findLastVisibleItemPosition()
            ?: RecyclerView.NO_POSITION
        val itemCount = layoutManager?.itemCount ?: 0

        val isEmptyOrAllVisible = fileCount == 0 || itemCount == 0 ||
            firstVisible == RecyclerView.NO_POSITION ||
            (firstVisible <= 0 && lastVisible >= itemCount - 1)
        val atTop = isEmptyOrAllVisible || firstVisible <= 0 || !recyclerView.canScrollVertically(-1)
        val atBottom = isEmptyOrAllVisible || lastVisible >= itemCount - 1 || !recyclerView.canScrollVertically(1)

        applyStripState(
            barScrollTop,
            R.id.actionBrowseScrollToTop,
            R.id.actionBrowsePageUp,
            isScrollOverlayActive && !atTop,
        )
        applyStripState(
            barScrollBottom,
            R.id.actionBrowsePageDown,
            R.id.actionBrowseScrollToBottom,
            isScrollOverlayActive && !atBottom,
        )
        if (!isScrollOverlayActive || (atTop && atBottom)) {
            recyclerView.removeCallbacks(hideScrollButtonsRunnable)
        }
    }

    /** Shows floating jump strips during active scroll and schedules hide once scrolling settles. */
    fun onScrollStateChanged(newState: Int, fileCount: Int) {
        when (newState) {
            RecyclerView.SCROLL_STATE_DRAGGING,
            RecyclerView.SCROLL_STATE_SETTLING -> {
                recyclerView.removeCallbacks(hideScrollButtonsRunnable)
                isScrollOverlayActive = true
                updateScrollButtonsVisibility(fileCount)
            }
            RecyclerView.SCROLL_STATE_IDLE -> {
                updateScrollButtonsVisibility(fileCount)
                scheduleAutoHide()
            }
        }
    }

    /** Reveals floating jump strips on programmatic or wheel scroll deltas. */
    fun onScrolled(dy: Int, fileCount: Int) {
        if (dy == 0) return
        recyclerView.removeCallbacks(hideScrollButtonsRunnable)
        isScrollOverlayActive = true
        updateScrollButtonsVisibility(fileCount)
        if (recyclerView.scrollState == RecyclerView.SCROLL_STATE_IDLE) {
            scheduleAutoHide()
        }
    }

    /** Keeps jump strips briefly alive after a jump button tap so chained taps stay convenient. */
    fun onScrollButtonClicked(fileCount: Int) {
        recyclerView.removeCallbacks(hideScrollButtonsRunnable)
        isScrollOverlayActive = true
        scheduleVisibilityUpdate(fileCount)
        scheduleAutoHide()
    }

    /** Cancels any pending auto-hide callback when the host Activity is destroyed. */
    fun cleanup() {
        recyclerView.removeCallbacks(hideScrollButtonsRunnable)
    }

    private fun scheduleAutoHide() {
        recyclerView.removeCallbacks(hideScrollButtonsRunnable)
        recyclerView.postDelayed(hideScrollButtonsRunnable, IDLE_HIDE_DELAY_MS)
    }

    private fun hideScrollStrips() {
        if (activity.isDestroyed || activity.isFinishing) return
        isScrollOverlayActive = false
        applyStripState(barScrollTop, R.id.actionBrowseScrollToTop, R.id.actionBrowsePageUp, false)
        applyStripState(barScrollBottom, R.id.actionBrowsePageDown, R.id.actionBrowseScrollToBottom, false)
    }

    /**
     * Defers strip visibility sync until any pending layout pass settles (e.g. after submitList or
     * scrollToPositionWithOffset), preventing barScrollTop from reading stale pre-jump positions.
     */
    fun scheduleVisibilityUpdate(fileCount: Int) {
        recyclerView.postOnAnimation {
            if (activity.isDestroyed || activity.isFinishing) return@postOnAnimation
            if (recyclerView.isLayoutRequested || !recyclerView.isLaidOut) {
                recyclerView.doOnNextLayout { updateScrollButtonsVisibility(adapter.itemCount) }
            } else {
                updateScrollButtonsVisibility(fileCount)
            }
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

        /** Idle delay before floating scroll jump buttons fade away. */
        const val IDLE_HIDE_DELAY_MS = 1800L
    }
}
