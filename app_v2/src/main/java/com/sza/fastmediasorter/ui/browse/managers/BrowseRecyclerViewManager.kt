package com.sza.fastmediasorter.ui.browse.managers

import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Rect
import android.view.View
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.orientation.isWideLayout
import com.sza.fastmediasorter.domain.model.DisplayMode
import com.sza.fastmediasorter.ui.browse.MediaFileAdapter
import timber.log.Timber

/**
 * Manages RecyclerView configuration, adapter binding, and scroll behavior.
 * Handles layout manager switching (grid/list), span count calculation, and scroll position restoration.
 */
class BrowseRecyclerViewManager(
    private val recyclerView: RecyclerView,
    private val adapter: MediaFileAdapter,
    private val resources: Resources,
    private val callbacks: RecyclerViewCallbacks
) {

    interface RecyclerViewCallbacks {
        fun onDisplayModeChanged(displayMode: DisplayMode)
        fun updateToggleButton(iconResId: Int, descriptionResId: Int)
    }

    private val gridRowSpacing = GridRowSpacingItemDecoration()
    private var gridRowSpacingAttached = false

    /** Adds a fixed vertical gap below each grid cell so rows do not touch (S0419). */
    private class GridRowSpacingItemDecoration : RecyclerView.ItemDecoration() {
        override fun getItemOffsets(
            outRect: Rect,
            view: View,
            parent: RecyclerView,
            state: RecyclerView.State
        ) {
            outRect.bottom = (GRID_ROW_GAP_DP * parent.resources.displayMetrics.density).toInt()
        }
    }

    private companion object {
        const val GRID_ROW_GAP_DP = 4

        // No-thumbnail "plank" sizing (S0548): each plank spans at least four extension-cube
        // widths - one for the cube, three for the name area (which also holds the overflow
        // button). Cube dp values mirror MediaFileAdapter.GridNoThumbViewHolder.cubeSizePx().
        const val GRID_NO_THUMB_PLANK_CUBE_UNITS = 4
        const val GRID_NO_THUMB_CUBE_DP = 48f
        const val GRID_NO_THUMB_CUBE_COMPACT_DP = 24f

        // Card padding a grid cell adds to its thumbnail width, and the tablet break point
        // above which the grid never drops below three columns.
        const val GRID_CARD_PADDING_DP = 8f
        const val TABLET_WIDTH_DP = 600f
        const val TABLET_MIN_GRID_SPAN = 3
        const val WIDE_TABLET_WIDTH_DP = 840f
        const val WIDE_TABLET_MIN_GRID_ITEM_WIDTH_DP = 160f
        const val RETURNED_FOLDER_VIEWPORT_FRACTION = 3
    }

    init {
        // Set adapter immediately so RecyclerView never reports "No adapter attached"
        // before Activity's setupViews() block reaches the adapter assignment.
        recyclerView.adapter = adapter
    }

    fun initialize() {
        // RecyclerView already configured in Activity setupViews
    }

    fun updateDisplayMode(
        mode: DisplayMode,
        iconSize: Int,
        showVideoThumbnails: Boolean,
        isCompactMode: Boolean = false,
        disableThumbnails: Boolean = false,
        fallbackScrollPosition: Int = RecyclerView.NO_POSITION,
        returnedFolderPosition: Int = RecyclerView.NO_POSITION
    ) {
        Timber.d(
            "updateDisplayMode: mode=$mode, iconSize=$iconSize, compact=$isCompactMode, noThumbs=$disableThumbnails"
        )

        // Save current scroll position and offset before changing layout
        val capturedViewport = captureCurrentViewport()
        Timber.d(
            "updateDisplayMode: Saved scroll position=${capturedViewport.first}, offset=${capturedViewport.second}"
        )

        // Update adapter mode - always pass full iconSize; compact halving is done inside onBindViewHolder
        adapter.setGridMode(
            enabled = mode == DisplayMode.GRID,
            iconSize = iconSize
        )
        Timber.d("updateDisplayMode: Updated adapter gridMode=${mode == DisplayMode.GRID}")

        // The icon and the description both name the view a tap switches TO, never the current one.
        val (iconResId, descriptionResId) = when (mode) {
            DisplayMode.LIST -> R.drawable.ic_view_grid to R.string.cd_switch_to_grid_view
            DisplayMode.GRID -> R.drawable.ic_view_list to R.string.cd_switch_to_list_view
        }
        callbacks.updateToggleButton(iconResId, descriptionResId)

        val isWide = resources.configuration.isWideLayout()
        val displayMetrics = resources.displayMetrics
        val screenWidthDp = displayMetrics.widthPixels / displayMetrics.density

        val newLayoutManager = when (mode) {
            DisplayMode.LIST -> {
                val columnCount = calculateListSpanCount(screenWidthDp, isWide)
                if (columnCount > 1) {
                    Timber.d(
                        "UI_LAYOUT LIST wDp=${"%.0f".format(
                            screenWidthDp
                        )} fs=${"%.2f".format(resources.configuration.fontScale)} span=$columnCount"
                    )
                    Timber.d(
                        "updateDisplayMode: LIST dynamic columns=$columnCount (wide=$isWide, widthDp=$screenWidthDp)"
                    )
                    resolveLayoutManager(columnCount, asGrid = true)
                } else {
                    Timber.d(
                        "UI_LAYOUT LIST wDp=${"%.0f".format(
                            screenWidthDp
                        )} fs=${"%.2f".format(resources.configuration.fontScale)} span=1"
                    )
                    Timber.d("updateDisplayMode: Using Linear for LIST mode (widthDp=$screenWidthDp)")
                    resolveLayoutManager(spanCount = 1, asGrid = false)
                }
            }
            DisplayMode.GRID -> {
                val spanCount = calculateGridSpanCount(
                    screenWidthDp = screenWidthDp,
                    iconSize = iconSize,
                    isCompactMode = isCompactMode,
                    disableThumbnails = disableThumbnails
                )
                resolveLayoutManager(spanCount, asGrid = true)
            }
        }
        val layoutManagerChanged = recyclerView.layoutManager !== newLayoutManager
        if (layoutManagerChanged) {
            recyclerView.layoutManager = newLayoutManager
        }

        // Grid rows otherwise touch (card padding is 0dp); add a small vertical gap between rows (S0419).
        if (mode == DisplayMode.GRID) {
            if (!gridRowSpacingAttached) {
                recyclerView.addItemDecoration(gridRowSpacing)
                gridRowSpacingAttached = true
            }
        } else if (gridRowSpacingAttached) {
            recyclerView.removeItemDecoration(gridRowSpacing)
            gridRowSpacingAttached = false
        }

        // Restore scroll position after layout manager change, keeping returned folder in view on resize
        restoreViewportAfterLayoutChange(
            newLayoutManager = newLayoutManager,
            layoutManagerChanged = layoutManagerChanged,
            capturedViewport = capturedViewport,
            fallbackScrollPosition = fallbackScrollPosition,
            returnedFolderPosition = returnedFolderPosition
        )

        val managerState = if (layoutManagerChanged) "rebuilt" else "reused"
        Timber.d("updateDisplayMode: Layout manager $managerState as ${newLayoutManager::class.simpleName}")

        callbacks.onDisplayModeChanged(mode)
    }

    /**
     * S3282: assigning a freshly built layout manager drops the whole recycler pool and forces a
     * full re-layout with a fresh bind of every visible row. The attached manager is kept whenever
     * it already has the shape the caller asked for.
     */
    private fun resolveLayoutManager(spanCount: Int, asGrid: Boolean): RecyclerView.LayoutManager {
        val current = recyclerView.layoutManager
        val reusable = if (asGrid) {
            current is GridLayoutManager && current.spanCount == spanCount
        } else {
            current is LinearLayoutManager && current !is GridLayoutManager
        }
        return when {
            reusable -> requireNotNull(current)
            asGrid -> GridLayoutManager(recyclerView.context, spanCount)
            else -> LinearLayoutManager(recyclerView.context)
        }
    }

    fun cleanup() {
        // Release adapter resources if needed
    }

    private fun captureCurrentViewport(): Pair<Int, Int> {
        val currentLayoutManager = recyclerView.layoutManager as? LinearLayoutManager
        val scrollPosition = currentLayoutManager?.findFirstVisibleItemPosition() ?: RecyclerView.NO_POSITION
        val topOffset = if (scrollPosition >= 0) {
            currentLayoutManager?.findViewByPosition(scrollPosition)?.let { it.top - recyclerView.paddingTop } ?: 0
        } else {
            0
        }
        return scrollPosition to topOffset
    }

    private fun restoreViewportAfterLayoutChange(
        newLayoutManager: RecyclerView.LayoutManager,
        layoutManagerChanged: Boolean,
        capturedViewport: Pair<Int, Int>,
        fallbackScrollPosition: Int,
        returnedFolderPosition: Int
    ) {
        val (scrollPosition, topOffset) = capturedViewport
        val effectivePos = if (scrollPosition >= 0) scrollPosition else fallbackScrollPosition
        if (layoutManagerChanged && effectivePos >= 0) {
            val effectiveOffset = if (scrollPosition >= 0) topOffset else 0
            recyclerView.post {
                if (newLayoutManager is LinearLayoutManager) {
                    newLayoutManager.scrollToPositionWithOffset(effectivePos, effectiveOffset)
                    if (returnedFolderPosition >= 0) {
                        ensureReturnedFolderVisible(newLayoutManager, returnedFolderPosition)
                    }
                } else {
                    newLayoutManager.scrollToPosition(effectivePos)
                }
                Timber.d("updateDisplayMode: Restored scroll position=$effectivePos, offset=$effectiveOffset")
            }
        } else if (returnedFolderPosition >= 0 && newLayoutManager is LinearLayoutManager) {
            recyclerView.post {
                ensureReturnedFolderVisible(newLayoutManager, returnedFolderPosition)
            }
        }
    }

    private fun ensureReturnedFolderVisible(lm: LinearLayoutManager, returnedPosition: Int) {
        if (returnedPosition < 0 || returnedPosition >= adapter.itemCount) return
        val first = lm.findFirstVisibleItemPosition()
        val last = lm.findLastVisibleItemPosition()
        if (first == RecyclerView.NO_POSITION || returnedPosition < first || returnedPosition > last) {
            lm.scrollToPositionWithOffset(returnedPosition, recyclerView.height / RETURNED_FOLDER_VIEWPORT_FRACTION)
        }
    }

    private fun calculateGridSpanCount(
        screenWidthDp: Float,
        iconSize: Int,
        isCompactMode: Boolean,
        disableThumbnails: Boolean
    ): Int {
        // In compact mode use half the icon size for span count so more columns fit;
        // the adapter's onBindViewHolder renders each thumbnail at iconSize/2 internally.
        val effectiveIconSizeDp = (if (isCompactMode) iconSize / 2 else iconSize).toFloat()
        val rawItemWidthDp = effectiveIconSizeDp + GRID_CARD_PADDING_DP
        val itemWidthDp = if (!isCompactMode && !disableThumbnails && screenWidthDp >= WIDE_TABLET_WIDTH_DP) {
            maxOf(rawItemWidthDp, WIDE_TABLET_MIN_GRID_ITEM_WIDTH_DP)
        } else {
            rawItemWidthDp
        }

        // Calculate span count with minimum for tablets
        val calculatedSpanCount = (screenWidthDp / itemWidthDp).toInt()
        val baseSpanCount = if (screenWidthDp >= TABLET_WIDTH_DP) {
            calculatedSpanCount.coerceAtLeast(TABLET_MIN_GRID_SPAN)
        } else {
            calculatedSpanCount.coerceAtLeast(1)
        }

        // No-thumbnail grid renders horizontal "planks" (square extension cube + name).
        // Size each plank to at least four cube-widths - one cube plus three for the name
        // area, which also hosts the optional overflow button - so the name stays readable
        // whatever the overflow-menu setting (S0548; supersedes the S0419 halving, which was
        // tied to icon size and left the name only ~5 characters wide). Cube dp mirrors
        // MediaFileAdapter.GridNoThumbViewHolder.cubeSizePx().
        val spanCount = if (disableThumbnails) {
            val cubeDp = if (isCompactMode) GRID_NO_THUMB_CUBE_COMPACT_DP else GRID_NO_THUMB_CUBE_DP
            val minPlankWidthDp = cubeDp * GRID_NO_THUMB_PLANK_CUBE_UNITS + GRID_CARD_PADDING_DP
            (screenWidthDp / minPlankWidthDp).toInt().coerceAtLeast(1)
        } else {
            baseSpanCount
        }

        val widthLabel = "%.0f".format(screenWidthDp)
        val fontScaleLabel = "%.2f".format(resources.configuration.fontScale)
        val itemLabel = "%.0f".format(itemWidthDp)
        Timber.d(
            "UI_LAYOUT GRID wDp=$widthLabel fs=$fontScaleLabel item=$itemLabel span=$spanCount " +
                "compact=$isCompactMode noThumbs=$disableThumbnails"
        )
        Timber.d(
            "updateDisplayMode: Grid calculation - screenWidth=${screenWidthDp}dp, " +
                "itemWidth=${itemWidthDp}dp, spanCount=$spanCount " +
                "(base=$baseSpanCount, calculated=$calculatedSpanCount)"
        )
        return spanCount
    }

    private fun calculateListSpanCount(screenWidthDp: Float, isWide: Boolean): Int {
        val configuration = resources.configuration
        val isTelevision =
            (configuration.uiMode and Configuration.UI_MODE_TYPE_MASK) == Configuration.UI_MODE_TYPE_TELEVISION

        val horizontalPaddingDp = 8f
        val availableWidthDp = (screenWidthDp - horizontalPaddingDp).coerceAtLeast(0f)

        val baseMinCellWidthDp = when {
            isTelevision -> 320f
            // S0693: wide screens pack list rows at ~360dp so a wide-portrait tablet shows 2+ columns
            // instead of one sparse full-width row.
            isWide -> 360f
            else -> 460f
        }
        val adjustedMinCellWidthDp = baseMinCellWidthDp * configuration.fontScale.coerceIn(1.0f, 1.35f)

        val calculated = (availableWidthDp / adjustedMinCellWidthDp).toInt().coerceAtLeast(1)
        val maxColumns = if (isTelevision) 8 else 6
        return calculated.coerceIn(1, maxColumns)
    }
}
