package com.sza.fastmediasorter.ui.browse

import androidx.recyclerview.widget.AsyncDifferConfig
import androidx.recyclerview.widget.AsyncListDiffer
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListUpdateCallback
import androidx.recyclerview.widget.RecyclerView
import com.sza.fastmediasorter.ui.common.recycler.forEachChangedRun

/**
 * Threshold-gated list backing for [MediaFileAdapter].
 *
 * Small lists (up to [largeListThreshold] items on both sides) delegate to [AsyncListDiffer] so
 * ordinary folders keep incremental animations and partial payload binds. When either the outgoing
 * or incoming list exceeds [largeListThreshold], DiffUtil is bypassed in favor of direct list
 * replacement with structural tail insert/remove plus a viewport-bounded range rebind.
 *
 * Why: on 100k+ item folders, `DiffUtil.calculateDiff(detectMoves = true)` emits tens of thousands
 * of `MOVE` ops into `RecyclerView.AdapterHelper.mPendingUpdates`. On the next `onLayout()` pass
 * (for example, returning from `PlayerActivity`), `OpReorderer.reorderOps()` bubble-sorts those
 * ops in O(K^2) on the main thread, stalling for tens of seconds (ANR). Tail-delta + viewport
 * range updates emit at most two non-MOVE ops and rebind only attached and cached rows.
 */
internal class AdapterListController<T>(
    private val diffSubmitter: (List<T>?, Runnable?) -> Unit,
    private val diffCurrentList: () -> List<T>,
    private val visibleRangeProvider: () -> IntRange?,
    private val onRangeInserted: (position: Int, count: Int) -> Unit,
    private val onRangeRemoved: (position: Int, count: Int) -> Unit,
    private val onRangeChanged: (position: Int, count: Int, payload: Any?) -> Unit,
    private val onListChanged: (previousList: List<T>, currentList: List<T>) -> Unit,
    private val largeListThreshold: Int = LARGE_LIST_DIFF_THRESHOLD,
) {
    private var directList: List<T>? = null
    private var suppressDifferUpdates = false

    val currentList: List<T>
        get() = directList ?: diffCurrentList()

    val itemCount: Int
        get() = currentList.size

    val isDirectMode: Boolean
        get() = directList != null

    fun getItem(position: Int): T = currentList[position]

    internal fun shouldForwardDifferEvent(): Boolean = !suppressDifferUpdates && directList == null

    fun submitList(list: List<T>?, commitCallback: Runnable? = null) {
        val previousList = currentList
        val nextSize = list?.size ?: 0
        val useDirect = previousList.size > largeListThreshold || nextSize > largeListThreshold

        if (useDirect) {
            submitDirect(previousList, list ?: emptyList(), commitCallback)
        } else {
            submitViaDiffer(previousList, list, commitCallback)
        }
    }

    /**
     * Rebinds all items for small lists, or the visible viewport plus cache margin for large lists
     * so `AdapterHelper.applyUpdate` never scans 100k+ positions on the main thread.
     */
    fun notifyAllItemsChanged(payload: Any? = null) {
        notifyBoundedRange(rangeLimit = itemCount, payload = payload)
    }

    /**
     * Rebinds only positions matching [isChanged], collapsing contiguous runs into range updates.
     * Falls back to a viewport-bounded range update when more than [largeListThreshold] rows flip.
     */
    fun notifyChangedRuns(payload: Any, isChanged: (T) -> Boolean) {
        val list = currentList
        if (list.isEmpty()) return
        val runs = mutableListOf<Pair<Int, Int>>()
        var totalChanged = 0
        forEachChangedRun(
            size = list.size,
            isChanged = { index -> isChanged(list[index]) },
            onRun = { start, length ->
                totalChanged += length
                runs.add(start to length)
            },
        )
        if (totalChanged == 0) return
        if (totalChanged > largeListThreshold) {
            notifyBoundedRange(rangeLimit = list.size, payload = payload)
        } else {
            runs.forEach { (start, length) -> onRangeChanged(start, length, payload) }
        }
    }

    private fun submitDirect(
        previousList: List<T>,
        nextList: List<T>,
        commitCallback: Runnable?,
    ) {
        if (directList == null) {
            // Synchronously clear AsyncListDiffer and advance its generation counter so any
            // in-flight background DiffUtil discards its result when it completes.
            suppressDifferUpdates = true
            try {
                diffSubmitter(null, null)
            } finally {
                suppressDifferUpdates = false
            }
        } else if (directList === nextList) {
            commitCallback?.run()
            return
        }

        val oldSize = previousList.size
        val newSize = nextList.size
        directList = nextList

        dispatchDirectDiff(oldSize, newSize)
        onListChanged(previousList, nextList)
        commitCallback?.run()
    }

    private fun dispatchDirectDiff(oldSize: Int, newSize: Int) {
        val commonCount = minOf(oldSize, newSize)
        if (newSize > oldSize) {
            onRangeInserted(oldSize, newSize - oldSize)
        } else if (newSize < oldSize) {
            onRangeRemoved(newSize, oldSize - newSize)
        }
        if (commonCount > 0) {
            notifyBoundedRange(rangeLimit = commonCount, payload = null)
        }
    }

    private fun notifyBoundedRange(rangeLimit: Int, payload: Any?) {
        val visible = if (rangeLimit > largeListThreshold) visibleRangeProvider() else null
        when {
            rangeLimit <= 0 -> Unit
            rangeLimit <= largeListThreshold -> onRangeChanged(0, rangeLimit, payload)
            visible == null || visible.first >= rangeLimit ->
                onRangeChanged(0, minOf(rangeLimit, VIEWPORT_FALLBACK_COUNT), payload)
            else -> {
                val start = (visible.first - VIEWPORT_REBIND_MARGIN).coerceAtLeast(0)
                val end = (visible.last + VIEWPORT_REBIND_MARGIN).coerceAtMost(rangeLimit - 1)
                if (end >= start) onRangeChanged(start, end - start + 1, payload)
            }
        }
    }

    private fun submitViaDiffer(
        previousList: List<T>,
        nextList: List<T>?,
        commitCallback: Runnable?,
    ) {
        if (directList != null) {
            // Seed AsyncListDiffer synchronously with the current short list before leaving direct
            // mode so DiffUtil diffs against what RecyclerView actually displays.
            suppressDifferUpdates = true
            try {
                diffSubmitter(null, null)
                if (previousList.isNotEmpty()) {
                    diffSubmitter(previousList, null)
                }
                directList = null
            } finally {
                suppressDifferUpdates = false
            }
        }
        val wrappedCallback = Runnable {
            if (shouldForwardDifferEvent()) {
                onListChanged(previousList, currentList)
            }
            commitCallback?.run()
        }
        diffSubmitter(nextList, wrappedCallback)
    }

    companion object {
        const val LARGE_LIST_DIFF_THRESHOLD = 1_000
        private const val VIEWPORT_REBIND_MARGIN = 20
        private const val VIEWPORT_FALLBACK_COUNT = 60

        fun <T> createForAdapter(
            adapter: RecyclerView.Adapter<*>,
            diffCallback: DiffUtil.ItemCallback<T>,
            recyclerViewProvider: () -> RecyclerView?,
            onListChanged: (previousList: List<T>, currentList: List<T>) -> Unit,
            largeListThreshold: Int = LARGE_LIST_DIFF_THRESHOLD,
        ): AdapterListController<T> {
            lateinit var controller: AdapterListController<T>
            val guardedCallback = object : ListUpdateCallback {
                override fun onInserted(position: Int, count: Int) {
                    if (controller.shouldForwardDifferEvent()) {
                        adapter.notifyItemRangeInserted(position, count)
                    }
                }

                override fun onRemoved(position: Int, count: Int) {
                    if (controller.shouldForwardDifferEvent()) {
                        adapter.notifyItemRangeRemoved(position, count)
                    }
                }

                override fun onMoved(fromPosition: Int, toPosition: Int) {
                    if (controller.shouldForwardDifferEvent()) {
                        adapter.notifyItemMoved(fromPosition, toPosition)
                    }
                }

                override fun onChanged(position: Int, count: Int, payload: Any?) {
                    if (controller.shouldForwardDifferEvent()) {
                        adapter.notifyItemRangeChanged(position, count, payload)
                    }
                }
            }
            val differ = AsyncListDiffer(
                guardedCallback,
                AsyncDifferConfig.Builder(diffCallback).build(),
            )
            controller = AdapterListController(
                diffSubmitter = { list, callback -> differ.submitList(list, callback) },
                diffCurrentList = { differ.currentList },
                visibleRangeProvider = { visibleRangeOf(recyclerViewProvider()) },
                onRangeInserted = { position, count -> adapter.notifyItemRangeInserted(position, count) },
                onRangeRemoved = { position, count -> adapter.notifyItemRangeRemoved(position, count) },
                onRangeChanged = { position, count, payload ->
                    if (payload != null) {
                        adapter.notifyItemRangeChanged(position, count, payload)
                    } else {
                        adapter.notifyItemRangeChanged(position, count)
                    }
                },
                onListChanged = onListChanged,
                largeListThreshold = largeListThreshold,
            )
            return controller
        }

        private fun visibleRangeOf(recyclerView: RecyclerView?): IntRange? {
            val lm = recyclerView?.layoutManager as? LinearLayoutManager ?: return null
            val first = lm.findFirstVisibleItemPosition()
            val last = lm.findLastVisibleItemPosition()
            return if (first != RecyclerView.NO_POSITION && last >= first) first..last else null
        }
    }
}
