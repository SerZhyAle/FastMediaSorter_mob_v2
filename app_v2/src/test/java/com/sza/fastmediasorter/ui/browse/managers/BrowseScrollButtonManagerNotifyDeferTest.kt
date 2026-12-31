package com.sza.fastmediasorter.ui.browse.managers

import android.app.Activity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.ui.browse.MediaFileAdapter
import com.sza.fastmediasorter.ui.common.widget.ActionBarView
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * S5269: a notify deferred while RecyclerView is busy must ride the animation frame and survive a
 * scroll. The pre-fix retry used post(), which re-runs inside the same frame, so the five-attempt
 * budget burned in a couple of milliseconds and the notify was dropped while a fling was still
 * running.
 */
class BrowseScrollButtonManagerNotifyDeferTest {

    private val activity = mockk<Activity>(relaxed = true)
    private val adapter = mockk<MediaFileAdapter>(relaxed = true)
    private val barScrollTop = mockk<ActionBarView>(relaxed = true)
    private val barScrollBottom = mockk<ActionBarView>(relaxed = true)

    private fun manager(recyclerView: RecyclerView) =
        BrowseScrollButtonManager(activity, recyclerView, adapter, barScrollTop, barScrollBottom)

    @Test
    fun computingLayout_repostsOnNextAnimationFrameInsteadOfSameFramePost() {
        val recyclerView = mockk<RecyclerView>(relaxed = true)
        every { recyclerView.isComputingLayout } returns true
        every { recyclerView.scrollState } returns RecyclerView.SCROLL_STATE_IDLE
        val posted = mutableListOf<Runnable>()
        every { recyclerView.postOnAnimation(any()) } answers {
            posted.add(firstArg())
            Unit
        }
        val manager = manager(recyclerView)

        manager.notifyItemRangeChangedSafely(START, COUNT, PAYLOAD, "test")

        verify(exactly = 0) { adapter.notifyItemRangeChanged(any(), any(), any()) }
        verify(exactly = 0) { recyclerView.post(any<Runnable>()) }
        assertEquals(1, posted.size)

        runNextFrame(posted, alreadyRun = 0)

        assertEquals(2, posted.size)
        verify(exactly = 0) { adapter.notifyItemRangeChanged(any(), any(), any()) }
    }

    @Test
    fun midScroll_keepsNotifyQueuedUntilScrollIdleThenDrains() {
        val recyclerView = mockk<RecyclerView>(relaxed = true)
        every { recyclerView.isComputingLayout } returns false
        every { recyclerView.scrollState } returns RecyclerView.SCROLL_STATE_DRAGGING
        val listeners = mutableListOf<RecyclerView.OnScrollListener>()
        every { recyclerView.addOnScrollListener(any()) } answers {
            listeners.add(firstArg())
            Unit
        }
        val manager = manager(recyclerView)

        manager.notifyItemRangeChangedSafely(START, COUNT, PAYLOAD, "test")
        manager.notifyItemRangeChangedSafely(OTHER_START, OTHER_COUNT, PAYLOAD, "test")

        verify(exactly = 0) { adapter.notifyItemRangeChanged(any(), any(), any()) }
        verify(exactly = 0) { recyclerView.postOnAnimation(any()) }
        assertEquals(1, listeners.size)

        every { recyclerView.scrollState } returns RecyclerView.SCROLL_STATE_IDLE
        every { adapter.itemCount } returns ITEM_COUNT
        listeners.single().onScrollStateChanged(recyclerView, RecyclerView.SCROLL_STATE_IDLE)

        verify(exactly = 1) { recyclerView.removeOnScrollListener(any()) }
        verify(exactly = 1) { adapter.notifyItemRangeChanged(START, COUNT, PAYLOAD) }
        verify(exactly = 1) { adapter.notifyItemRangeChanged(OTHER_START, OTHER_COUNT, PAYLOAD) }
    }

    @Test
    fun stillComputingAfterFrameBudget_dropsNotifyInsteadOfBusyLooping() {
        val recyclerView = mockk<RecyclerView>(relaxed = true)
        every { recyclerView.isComputingLayout } returns true
        every { recyclerView.scrollState } returns RecyclerView.SCROLL_STATE_IDLE
        val posted = mutableListOf<Runnable>()
        every { recyclerView.postOnAnimation(any()) } answers {
            posted.add(firstArg())
            Unit
        }
        val manager = manager(recyclerView)

        manager.notifyItemRangeChangedSafely(START, COUNT, PAYLOAD, "test")
        // MAX_DEFER_ATTEMPTS = 5: each queued runnable is one animation frame, the sixth run drops.
        var alreadyRun = 0
        repeat(POST_RUNS) { alreadyRun = runNextFrame(posted, alreadyRun) }

        assertEquals(MAX_DEFER_ATTEMPTS, posted.size)
        verify(exactly = 0) { adapter.notifyItemRangeChanged(any(), any(), any()) }
    }

    @Test
    fun updateScrollButtonsVisibility_hidesTopStripAtListTopAndAddsNoRightPadding() {
        val layoutManager = mockk<LinearLayoutManager>(relaxed = true)
        every { layoutManager.findFirstVisibleItemPosition() } returns 0
        every { layoutManager.findLastVisibleItemPosition() } returns LAST_VISIBLE_MID
        every { layoutManager.itemCount } returns ITEM_COUNT
        val recyclerView = mockk<RecyclerView>(relaxed = true)
        every { recyclerView.layoutManager } returns layoutManager
        every { recyclerView.canScrollVertically(-1) } returns false
        every { recyclerView.canScrollVertically(1) } returns true
        val manager = manager(recyclerView)

        // The strips float only while the list is being scrolled.
        manager.onScrolled(SCROLL_DY, ITEM_COUNT)

        verify { barScrollTop.setActionVisible(R.id.actionBrowseScrollToTop, false) }
        verify { barScrollTop.setActionVisible(R.id.actionBrowsePageUp, false) }
        verify { barScrollBottom.setActionVisible(R.id.actionBrowsePageDown, true) }
        verify { barScrollBottom.setActionVisible(R.id.actionBrowseScrollToBottom, true) }
        verify(exactly = 0) { recyclerView.setPaddingRelative(any(), any(), any(), any()) }
    }

    @Test
    fun updateScrollButtonsVisibility_hidesTopStripWhenCannotScrollUpEvenIfFirstVisiblePositive() {
        val layoutManager = mockk<LinearLayoutManager>(relaxed = true)
        every { layoutManager.findFirstVisibleItemPosition() } returns 1
        every { layoutManager.findLastVisibleItemPosition() } returns LAST_VISIBLE_MID
        every { layoutManager.itemCount } returns ITEM_COUNT
        val recyclerView = mockk<RecyclerView>(relaxed = true)
        every { recyclerView.layoutManager } returns layoutManager
        every { recyclerView.canScrollVertically(-1) } returns false
        every { recyclerView.canScrollVertically(1) } returns true
        val manager = manager(recyclerView)

        manager.onScrolled(SCROLL_DY, ITEM_COUNT)

        verify { barScrollTop.setActionVisible(R.id.actionBrowseScrollToTop, false) }
        verify { barScrollTop.setActionVisible(R.id.actionBrowsePageUp, false) }
    }

    /**
     * Runs what was posted since the previous frame, each runnable once, as Choreographer does: a
     * re-post lands in the next frame. Iterating [posted] directly would fail on the re-post it
     * appends, and re-running old runnables would re-post frames the real loop never repeats.
     */
    private fun runNextFrame(posted: List<Runnable>, alreadyRun: Int): Int {
        val frame = posted.subList(alreadyRun, posted.size).toList()
        frame.forEach { it.run() }
        return alreadyRun + frame.size
    }

    private companion object {
        const val START = 2
        const val COUNT = 3
        const val OTHER_START = 8
        const val OTHER_COUNT = 2
        const val LAST_VISIBLE_MID = 6
        const val ITEM_COUNT = 20
        const val PAYLOAD = "LOAD_THUMBNAILS"
        const val SCROLL_DY = 1
        const val POST_RUNS = 10
        const val MAX_DEFER_ATTEMPTS = 5
    }
}
