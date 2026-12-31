package com.sza.fastmediasorter.ui.browse.managers

import android.app.Activity
import android.view.View
import androidx.core.view.isVisible
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.SortMode
import com.sza.fastmediasorter.ui.browse.BrowseState
import com.sza.fastmediasorter.ui.browse.FolderScrollPosition
import com.sza.fastmediasorter.ui.browse.MediaFileAdapter
import com.sza.fastmediasorter.ui.browse.normalizeBrowseFolderKey
import timber.log.Timber

/**
 * Manages the submitList callback logic for BrowseActivity:
 * - Deferred thumbnail loading (visible range detection + notifyItemRangeChanged)
 * - Empty state visibility
 * - Scroll restoration (lastViewedFile / lastScrollPosition)
 * - Heap protection (Glide memory cache trimming)
 *
 * Extracted from BrowseActivity (Wave 1.5 decomposition - IV.1).
 */
class BrowseListSubmitManager(
    private val activity: Activity,
    private val recyclerView: RecyclerView,
    private val adapter: MediaFileAdapter,
    private val emptyStateView: View,
    private val scrollButtonManager: BrowseScrollButtonManager,
    private val shouldShowEmptyProvider: () -> Boolean,
    private val savedFolderScrollProvider: () -> FolderScrollPosition? = { null }
) {
    /** Flag for scroll restoration after PlayerActivity return. */
    var shouldScrollToLastViewed = false

    /** Flag for first-load scroll restoration. */
    var pendingScrollRestore = true

    /** A file the opener asked to be shown; kept until a submitted list carries it. */
    var pendingRevealName: String? = null
    var onRevealed: (MediaFile) -> Unit = {}

    /** Notified with visible adapter range after list commit/restore so lazy folder counts run. */
    var onVisibleRangeChanged: (Int, Int) -> Unit = { _, _ -> }

    private var shownSortMode: SortMode? = null
    private var shownFiles: List<MediaFile>? = null
    private var awaitingReorderedList = false
    private var lastConsumedFolderRestoreId: Long = 0L
    private var applyingFolderRestore: Boolean = false

    val isRestoringFolderScroll: Boolean
        get() = applyingFolderRestore

    /**
     * Called inside the submitList {} callback. Handles thumbnail triggering,
     * empty state, scroll restoration, and heap protection.
     */
    fun onListSubmitted(state: BrowseState) {
        if (activity.isDestroyed || activity.isFinishing) {
            Timber.w("submitList callback: Activity destroyed/finishing, skipping")
            return
        }

        Timber.d("=== submitList CALLBACK START ===")
        Timber.d("Adapter list submitted, itemCount=${adapter.itemCount}")

        triggerDeferredThumbnails()
        updateEmptyState()
        restoreScrollPosition(state, consumeReorder(state))
        notifyVisibleFolderCounts()

        // Update scroll buttons after layout settles
        scrollButtonManager.scheduleVisibilityUpdate(adapter.itemCount)

        // Heap protection: if heap >85% used, trim Glide memory cache
        val maxMem = Runtime.getRuntime().maxMemory()
        val usedMem = Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()
        val heapPct = (usedMem * 100L / maxMem).toInt()
        if (heapPct > 85) {
            Timber.w("HEAP_MONITOR: $heapPct% used - clearing Glide memory cache")
            com.bumptech.glide.Glide.get(activity).clearMemory()
        }
    }

    // ── Thumbnail deferred loading ──────────────────────────────────────────

    private fun triggerDeferredThumbnails() {
        if (adapter.itemCount <= 0) {
            Timber.d("Empty list, resetting skipInitialThumbnailLoad")
            adapter.setSkipInitialThumbnailLoad(false)
            return
        }

        if (recyclerView.isLaidOut && recyclerView.childCount > 0) {
            triggerThumbnailsImmediate("submitList immediate")
            adapter.setSkipInitialThumbnailLoad(false)
        } else {
            recyclerView.post {
                if (activity.isDestroyed || activity.isFinishing) return@post
                if (recyclerView.childCount > 0) {
                    triggerThumbnailsImmediate("submitList post")
                } else {
                    retryOnFirstChildAttach()
                }
                adapter.setSkipInitialThumbnailLoad(false)
            }
        }
    }

    fun notifyVisibleFolderCounts() {
        val itemCount = adapter.itemCount
        if (itemCount <= 0) return

        fun dispatch() {
            if (activity.isDestroyed || activity.isFinishing) return
            val count = adapter.itemCount
            if (count <= 0) return
            val (first, last) = getVisibleRange()
            if (first in 0 until count && last >= first) {
                onVisibleRangeChanged(first, minOf(last, count - 1))
            }
        }

        if (recyclerView.isLaidOut && recyclerView.childCount > 0) {
            dispatch()
        } else {
            recyclerView.post { dispatch() }
        }
    }

    private fun triggerThumbnailsImmediate(source: String) {
        notifyVisibleThumbnailRange(source)
    }

    private fun notifyVisibleThumbnailRange(source: String) {
        val itemCount = adapter.itemCount
        if (itemCount <= 0) return

        val (first, last) = getVisibleRange()
        if (first < 0 || last < first) return

        // RecyclerView can report pre-submit positions immediately after a list shrink.
        // Skipping stale ranges avoids an out-of-bounds notify before layout catches up.
        if (first >= itemCount) {
            Timber.d("$source: visible range stale start=$first itemCount=$itemCount")
            return
        }

        val boundedLast = minOf(last, itemCount - 1)
        scrollButtonManager.notifyItemRangeChangedSafely(
            start = first,
            count = boundedLast - first + 1,
            payload = "LOAD_THUMBNAILS",
            source = source
        )
    }

    private fun retryOnFirstChildAttach() {
        recyclerView.addOnChildAttachStateChangeListener(object : RecyclerView.OnChildAttachStateChangeListener {
            override fun onChildViewAttachedToWindow(view: View) {
                recyclerView.removeOnChildAttachStateChangeListener(this)
                if (activity.isDestroyed || activity.isFinishing) return
                val (f, l) = getVisibleRange()
                if (f >= 0 && l >= f) {
                    notifyVisibleThumbnailRange("submitList childAttach")
                }
            }
            override fun onChildViewDetachedFromWindow(view: View) {}
        })
    }

    private fun getVisibleRange(): Pair<Int, Int> {
        val lm = recyclerView.layoutManager
        val first = when (lm) {
            is LinearLayoutManager -> lm.findFirstVisibleItemPosition()
            is GridLayoutManager -> lm.findFirstVisibleItemPosition()
            else -> 0
        }
        val last = when (lm) {
            is LinearLayoutManager -> lm.findLastVisibleItemPosition()
            is GridLayoutManager -> lm.findLastVisibleItemPosition()
            else -> minOf(20, adapter.itemCount - 1)
        }
        return first to last
    }

    // ── Empty state ─────────────────────────────────────────────────────────

    private fun updateEmptyState() {
        val itemCount = adapter.itemCount
        if (itemCount > 0) {
            emptyStateView.isVisible = false
        } else {
            emptyStateView.isVisible = shouldShowEmptyProvider()
        }
    }

    // ── Scroll restoration ──────────────────────────────────────────────────

    private fun restoreScrollPosition(state: BrowseState, startAtTop: Boolean) {
        val itemCount = adapter.itemCount
        if (itemCount <= 0 || revealPendingFile(state)) return

        val pendingFolder = state.pendingFolderScrollRestore
        if (pendingFolder != null &&
            pendingFolder.requestId != lastConsumedFolderRestoreId &&
            pendingFolder.folderKey == state.mediaFilesPath
        ) {
            lastConsumedFolderRestoreId = pendingFolder.requestId
            pendingScrollRestore = false
            shouldScrollToLastViewed = false
            applyFolderScrollRestore(state.mediaFiles, pendingFolder.position)
            return
        }

        when {
            // Priority 1: return from PlayerActivity
            shouldScrollToLastViewed -> restoreLastViewed(state)
            // Priority 2: first open
            pendingScrollRestore -> restoreSavedPosition(state, itemCount)
            // Priority 3: a new order is read from its first row; RecyclerView would otherwise
            // follow the previously visible item to wherever it moved.
            startAtTop -> scrollToPosition(0)
        }
    }

    /** True when the asked-for file is listed now; it outranks every saved scroll position. */
    private fun revealPendingFile(state: BrowseState): Boolean {
        val position = state.mediaFiles.indexOfFirst { it.name == pendingRevealName }
        if (position < 0) return false
        pendingRevealName = null
        pendingScrollRestore = false
        scrollToPosition(position)
        onRevealed(state.mediaFiles[position])
        return true
    }

    /**
     * True for the submission that first carries the list in a newly requested order. The request
     * and the reordered list usually arrive in separate state emissions, so the request is held.
     */
    private fun consumeReorder(state: BrowseState): Boolean {
        val modeChanged = shownSortMode != null && shownSortMode != state.sortMode
        // isSorting also covers a repeated RANDOM pick, which reshuffles without changing the mode.
        if (modeChanged || state.isSorting) awaitingReorderedList = true
        val replaced = state.mediaFiles !== shownFiles && state.mediaFiles.isNotEmpty()
        val arrived = awaitingReorderedList && replaced
        if (arrived) awaitingReorderedList = false
        shownSortMode = state.sortMode
        shownFiles = state.mediaFiles
        return arrived
    }

    private fun restoreLastViewed(state: BrowseState) {
        shouldScrollToLastViewed = false
        val lastViewedPath = state.resource?.lastViewedFile ?: return
        val position = state.mediaFiles.indexOfFirst { it.path == lastViewedPath }
        if (position >= 0) {
            scrollToPosition(position)
            Timber.i("submitList: restored to lastViewedFile at $position")
        } else {
            Timber.w("submitList: lastViewedFile not found: $lastViewedPath")
        }
    }

    private fun restoreSavedPosition(state: BrowseState, itemCount: Int) {
        pendingScrollRestore = false
        val savedFolder = savedFolderScrollProvider()
        if (savedFolder != null && (savedFolder.firstVisiblePosition > 0 || savedFolder.returnedFolderPath != null)) {
            applyFolderScrollRestore(state.mediaFiles, savedFolder)
            return
        }
        val position = state.resource?.lastScrollPosition ?: 0
        if (position > 0 && position < itemCount) {
            scrollToPosition(position)
            Timber.i("submitList: restored to saved position $position")
        }
    }

    private fun applyFolderScrollRestore(files: List<MediaFile>, saved: FolderScrollPosition) {
        val target = resolveScrollTarget(files, saved) ?: return
        val returnedKey = normalizeBrowseFolderKey(saved.returnedFolderPath)
        val returnedIndex = if (returnedKey != null) {
            files.indexOfFirst { it.isDirectory && normalizeBrowseFolderKey(it.path) == returnedKey }
        } else {
            -1
        }
        applyingFolderRestore = true
        recyclerView.post {
            if (activity.isDestroyed || activity.isFinishing) {
                applyingFolderRestore = false
                return@post
            }
            applyPositionWithOffset(target.first, target.second)
            if (returnedIndex >= 0) {
                ensureReturnedFolderVisibleAndFocused(returnedIndex)
            } else {
                applyingFolderRestore = false
                scrollButtonManager.scheduleVisibilityUpdate(adapter.itemCount)
            }
        }
    }

    private fun ensureReturnedFolderVisibleAndFocused(returnedIndex: Int) {
        recyclerView.post {
            if (activity.isDestroyed || activity.isFinishing) {
                applyingFolderRestore = false
                return@post
            }
            val lm = recyclerView.layoutManager as? LinearLayoutManager
            if (lm != null && returnedIndex < adapter.itemCount) {
                val first = lm.findFirstVisibleItemPosition()
                val last = lm.findLastVisibleItemPosition()
                if (first == RecyclerView.NO_POSITION || returnedIndex < first || returnedIndex > last) {
                    val offset = recyclerView.height / RETURNED_FOLDER_VIEWPORT_FRACTION
                    lm.scrollToPositionWithOffset(returnedIndex, offset)
                }
                if (recyclerView.hasFocus()) {
                    lm.findViewByPosition(returnedIndex)?.requestFocus()
                }
            }
            applyingFolderRestore = false
            scrollButtonManager.scheduleVisibilityUpdate(adapter.itemCount)
        }
    }

    private fun applyPositionWithOffset(position: Int, offsetPx: Int) {
        val lm = recyclerView.layoutManager
        when (lm) {
            is LinearLayoutManager -> lm.scrollToPositionWithOffset(position, offsetPx)
            else -> recyclerView.scrollToPosition(position)
        }
    }

    private fun scrollToPosition(position: Int) {
        recyclerView.post {
            if (activity.isDestroyed || activity.isFinishing) return@post
            applyPositionWithOffset(position, 0)
            scrollButtonManager.scheduleVisibilityUpdate(adapter.itemCount)
        }
    }

    companion object {
        private const val RETURNED_FOLDER_VIEWPORT_FRACTION = 3

        internal fun resolveScrollTarget(
            files: List<MediaFile>,
            saved: FolderScrollPosition
        ): Pair<Int, Int>? {
            val anchorKey = normalizeBrowseFolderKey(saved.anchorPath)
            val anchorIndex = if (anchorKey != null) {
                files.indexOfFirst { normalizeBrowseFolderKey(it.path) == anchorKey }
            } else {
                -1
            }
            val returnedKey = normalizeBrowseFolderKey(saved.returnedFolderPath)
            val returnedIndex = if (returnedKey != null) {
                files.indexOfFirst { it.isDirectory && normalizeBrowseFolderKey(it.path) == returnedKey }
            } else {
                -1
            }
            return when {
                files.isEmpty() -> null
                anchorIndex >= 0 -> {
                    val offset = if (anchorIndex == saved.firstVisiblePosition) saved.topOffsetPx else 0
                    anchorIndex to offset
                }
                returnedIndex >= 0 -> returnedIndex to 0
                else -> {
                    val clamped = saved.firstVisiblePosition.coerceIn(0, files.lastIndex)
                    val offset = if (clamped == saved.firstVisiblePosition) saved.topOffsetPx else 0
                    clamped to offset
                }
            }
        }
    }
}
