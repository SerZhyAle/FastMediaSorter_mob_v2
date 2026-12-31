package com.sza.fastmediasorter.ui.main.helpers

import android.content.Context
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.GridLayout
import android.widget.PopupWindow
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.children
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.PopupMainDropdownGridBinding

/**
 * Anchored grid popup whose height never leaves the system-bar/cutout safe area: when the cells are
 * taller than the space below the anchor, the grid scrolls vertically instead of running off-screen.
 * Shared by the top-bar dropdown and the programs-panel overflow so the bound logic has one copy (S3214).
 */
class BoundedGridPopupManager {

    private var activePopup: PopupWindow? = null

    fun show(
        anchor: View,
        columnCount: Int,
        equalColumns: Boolean,
        buildCells: (grid: GridLayout, dismiss: () -> Unit) -> List<View>,
    ): PopupWindow {
        dismiss()
        val context = anchor.context
        val binding = PopupMainDropdownGridBinding.inflate(LayoutInflater.from(context))
        val grid = binding.gridContainer
        grid.columnCount = columnCount
        val cells = buildCells(grid) { dismiss() }

        val popup = PopupWindow(
            binding.root,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            true,
        ).apply {
            isOutsideTouchable = true
            isFocusable = true
            setBackgroundDrawable(resolvePopupBackground(context))
            elevation = context.resources.getDimension(R.dimen.card_elevation)
        }

        val safe = ViewCompat.getRootWindowInsets(anchor)
            ?.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
        val windowBounds = resolveWindowBounds(anchor, context)

        // S4837: one margin per side - a popup as wide as the screen minus a single margin is pushed
        // flush to the right edge by the window manager, which leaves the gap on one side only.
        val maxWidth = windowBounds.width - (safe?.left ?: 0) - (safe?.right ?: 0) - 2 * POPUP_MARGIN_PX
        val gridPadding = grid.paddingLeft + grid.paddingRight
        val columnGap = if (columnCount > 1) {
            context.resources.getDimensionPixelSize(R.dimen.token_spacing_16)
        } else {
            0
        }
        applyCellSizing(binding, grid, popup, cells, columnCount, equalColumns, maxWidth, gridPadding, columnGap)
        cells.forEach { grid.addView(it) }

        val location = IntArray(COORD_PAIR_SIZE)
        anchor.getLocationOnScreen(location)
        val maxHeight = resolveMaxHeight(
            screenHeight = windowBounds.height,
            anchorBottom = (location[1] + anchor.height) - windowBounds.top,
            topInset = safe?.top ?: 0,
            bottomInset = safe?.bottom ?: 0,
        )
        val bgPadding = Rect().also { popup.background?.getPadding(it) }
        val maxContentHeight = resolveContentMaxHeight(maxHeight, bgPadding.top + bgPadding.bottom)
        binding.scrollView.post {
            if (binding.root.measuredHeight > maxContentHeight) {
                binding.scrollView.layoutParams = binding.scrollView.layoutParams.apply { height = maxContentHeight }
            }
            if (!equalColumns) trimOverflowingCells(grid, maxWidth, columnCount, gridPadding, columnGap)
        }

        val popupWidth = measurePopupWidth(binding.root, popup, equalColumns, maxWidth)
        val offset = resolveAnchorOffset(anchor, popupWidth, windowBounds, safe)
        activePopup = popup
        popup.showAsDropDown(anchor, offset, 0)
        return popup
    }

    private data class WindowBounds(val left: Int, val top: Int, val width: Int, val height: Int)

    /**
     * Reads window dimensions from the anchor's DecorView so height matches the coordinate space of
     * [ViewCompat.getRootWindowInsets]. On API 30, `displayMetrics.heightPixels` already excludes the
     * navigation bar, so subtracting `bottomInset` from it double-counted the bar and clipped the last row.
     */
    private fun resolveWindowBounds(anchor: View, context: Context): WindowBounds {
        val metrics = context.resources.displayMetrics
        val rootView = anchor.rootView
        if (rootView.width <= 0 || rootView.height <= 0) {
            return WindowBounds(0, 0, metrics.widthPixels, metrics.heightPixels)
        }
        val rootLocation = IntArray(COORD_PAIR_SIZE).also { rootView.getLocationOnScreen(it) }
        return WindowBounds(rootLocation[0], rootLocation[1], rootView.width, rootView.height)
    }

    @Suppress("LongParameterList")
    private fun applyCellSizing(
        binding: PopupMainDropdownGridBinding,
        grid: GridLayout,
        popup: PopupWindow,
        cells: List<View>,
        columnCount: Int,
        equalColumns: Boolean,
        maxWidth: Int,
        gridPadding: Int,
        columnGap: Int,
    ) {
        if (equalColumns) {
            val widest = cells.filterNot(::isFullSpan).maxOfOrNull { measureCellWidth(it) } ?: 0
            // Weighted columns only stretch under an EXACTLY width, so the containers must fill the popup.
            binding.scrollView.layoutParams.width = ViewGroup.LayoutParams.MATCH_PARENT
            grid.layoutParams.width = ViewGroup.LayoutParams.MATCH_PARENT
            var colIndex = 0
            cells.forEach { cell ->
                if (isFullSpan(cell)) {
                    cell.layoutParams = fullSpanLayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, columnCount)
                    colIndex = 0
                } else {
                    cell.layoutParams = GridLayout.LayoutParams().apply {
                        width = 0
                        columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                        marginEnd = columnGapForIndex(colIndex, columnCount, columnGap)
                    }
                    colIndex++
                }
            }
            popup.width = resolveGridWidth(widest, columnCount, gridPadding, maxWidth, columnGap)
        } else {
            val cellMaxWidth = resolveCellMaxWidth(maxWidth, columnCount, gridPadding, columnGap)
            capCellsToColumnShare(cells, cellMaxWidth, columnCount, columnGap)
        }
    }

    private fun measurePopupWidth(root: View, popup: PopupWindow, equalColumns: Boolean, maxWidth: Int): Int {
        if (equalColumns) return popup.width
        root.measure(
            View.MeasureSpec.makeMeasureSpec(maxWidth, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        val backgroundPadding = Rect()
        popup.background?.getPadding(backgroundPadding)
        return root.measuredWidth + backgroundPadding.left + backgroundPadding.right
    }

    private fun resolveAnchorOffset(
        anchor: View,
        popupWidth: Int,
        windowBounds: WindowBounds,
        safe: Insets?,
    ): Int {
        val anchorLeft = IntArray(COORD_PAIR_SIZE).also { anchor.getLocationOnScreen(it) }[0] - windowBounds.left
        val defaultLeft = if (anchor.layoutDirection == View.LAYOUT_DIRECTION_RTL) {
            anchorLeft + anchor.width - popupWidth
        } else {
            anchorLeft
        }
        return resolveHorizontalOffset(defaultLeft, popupWidth, windowBounds.width, safe?.left ?: 0, safe?.right ?: 0)
    }

    fun dismiss() {
        activePopup?.dismiss()
        activePopup = null
    }

    /**
     * S1736: with unequal columns nothing bounded the row - both the popup and the grid wrap their
     * content - so a cell wider than its share of the screen was sliced by the popup edge mid-word
     * ("Быстрый перевод с камеры" read as "Быстрый перевод с камер"). Pinning the over-wide cell to its
     * share hands the cut back to the cell layout's own `ellipsize`, which says it is cutting.
     */
    private fun capCellsToColumnShare(cells: List<View>, cellMaxWidth: Int, columnCount: Int, columnGap: Int) {
        var colIndex = 0
        cells.forEach { cell ->
            if (isFullSpan(cell)) {
                cell.layoutParams = fullSpanLayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, columnCount)
                colIndex = 0
            } else {
                val endGap = columnGapForIndex(colIndex, columnCount, columnGap)
                val width = if (cellMaxWidth > 0 && measureCellWidth(cell) > cellMaxWidth) {
                    cellMaxWidth
                } else {
                    ViewGroup.LayoutParams.WRAP_CONTENT
                }
                if (endGap > 0 || width != ViewGroup.LayoutParams.WRAP_CONTENT) {
                    pinCellWidth(cell, width, endGap)
                }
                colIndex++
            }
        }
    }

    /**
     * S4709: the pre-layout cap above trusts a measure taken before the popup is attached. On a 360dp
     * ru screen it still left the left column wider than its share, so the right column ended past the
     * popup edge and the window cut "Запись с диктофона" mid-word with no ellipsis. The laid-out right
     * edge is the real figure: when it passes the safe width, every cell wider than its column share is
     * pinned to that share, which hands the cut back to the cell's own `ellipsize`.
     */
    private fun trimOverflowingCells(
        grid: GridLayout,
        maxWidth: Int,
        columnCount: Int,
        gridPadding: Int,
        columnGap: Int,
    ) {
        val laidOut = grid.children.toList()
        val rightmost = laidOut.filterNot(::isFullSpan).maxOfOrNull { it.right } ?: return
        val share = resolveCellMaxWidth(maxWidth, columnCount, gridPadding, columnGap)
        if (share <= 0 || resolveOverflow(rightmost, grid.paddingRight, maxWidth) == 0) return
        var colIndex = 0
        laidOut.forEach { cell ->
            if (isFullSpan(cell)) {
                colIndex = 0
            } else {
                if (cell.width > share) {
                    pinCellWidth(cell, share, columnGapForIndex(colIndex, columnCount, columnGap))
                }
                colIndex++
            }
        }
    }

    private fun isFullSpan(view: View): Boolean = view.tag == FULL_SPAN_TAG

    private fun fullSpanLayoutParams(cellWidth: Int, columnCount: Int): GridLayout.LayoutParams =
        GridLayout.LayoutParams().apply {
            width = cellWidth
            columnSpec = GridLayout.spec(0, columnCount.coerceAtLeast(1), GridLayout.FILL)
        }

    private fun pinCellWidth(cell: View, cellWidth: Int, endMargin: Int = 0) {
        cell.layoutParams = GridLayout.LayoutParams().apply {
            width = cellWidth
            marginEnd = endMargin
        }
    }

    private fun measureCellWidth(cell: View): Int {
        val unspecified = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        cell.measure(unspecified, unspecified)
        val lp = cell.layoutParams as? ViewGroup.MarginLayoutParams
        return cell.measuredWidth + (lp?.leftMargin ?: 0) + (lp?.rightMargin ?: 0)
    }

    private fun resolvePopupBackground(context: Context): Drawable {
        val attrs = context.obtainStyledAttributes(intArrayOf(com.google.android.material.R.attr.popupMenuBackground))
        val drawable = attrs.getDrawable(0)
        attrs.recycle()
        if (drawable != null) return drawable
        val surface = TypedValue()
        context.theme.resolveAttribute(com.google.android.material.R.attr.colorSurface, surface, true)
        return ColorDrawable(surface.data)
    }

    companion object {
        /** Marks a popup cell that spans all columns (section divider/header) instead of a single cell. */
        const val FULL_SPAN_TAG = "bounded_grid_full_span"

        private const val COORD_PAIR_SIZE = 2
        private const val POPUP_MARGIN_PX = 16
        private const val MIN_POPUP_HEIGHT_PX = 300

        /**
         * Space below the anchor, floored so a low anchor still gets a usable list (PopupWindow then
         * shifts it up), but never taller than the whole safe area - otherwise a short landscape screen
         * would get a floor it cannot hold.
         */
        internal fun resolveMaxHeight(screenHeight: Int, anchorBottom: Int, topInset: Int, bottomInset: Int): Int {
            val below = screenHeight - anchorBottom - bottomInset - POPUP_MARGIN_PX
            val safeArea = screenHeight - topInset - bottomInset - POPUP_MARGIN_PX
            return below.coerceAtLeast(MIN_POPUP_HEIGHT_PX).coerceAtMost(safeArea)
        }

        /** Available scroll viewport height inside the popup background's vertical padding. */
        internal fun resolveContentMaxHeight(maxHeight: Int, backgroundVerticalPadding: Int): Int =
            (maxHeight - backgroundVerticalPadding.coerceAtLeast(0))
                .coerceAtLeast(MIN_POPUP_HEIGHT_PX.coerceAtMost(maxHeight))

        /** Inter-column gutter applied to every column except the trailing one in a multi-column grid. */
        internal fun columnGapForIndex(index: Int, columnCount: Int, columnGap: Int): Int =
            if (columnCount > 1 && index % columnCount < columnCount - 1) columnGap else 0

        /**
         * Offset from the popup's default left edge that keeps it inside both safe margins, moving it
         * the least distance. A popup wider than the span keeps its left margin and loses the right one.
         */
        internal fun resolveHorizontalOffset(
            defaultLeft: Int,
            popupWidth: Int,
            screenWidth: Int,
            safeLeft: Int,
            safeRight: Int,
        ): Int {
            val minLeft = safeLeft + POPUP_MARGIN_PX
            val maxLeft = screenWidth - safeRight - POPUP_MARGIN_PX - popupWidth
            return defaultLeft.coerceAtMost(maxLeft).coerceAtLeast(minLeft) - defaultLeft
        }

        internal fun resolveGridWidth(
            widestCell: Int,
            columnCount: Int,
            horizontalPadding: Int,
            maxWidth: Int,
            columnGap: Int = 0,
        ): Int {
            val gaps = columnGap * (columnCount - 1).coerceAtLeast(0)
            return minOf(widestCell * columnCount + horizontalPadding + gaps, maxWidth)
        }

        /** How far the laid-out cells reach past the safe width, counting the grid's end padding; 0 when they fit. */
        internal fun resolveOverflow(rightmostCellEdge: Int, gridPaddingEnd: Int, maxWidth: Int): Int =
            (rightmostCellEdge + gridPaddingEnd - maxWidth).coerceAtLeast(0)

        /** The width one column may take before the popup edge, not the cell's own ellipsize, does the cutting. */
        internal fun resolveCellMaxWidth(
            maxWidth: Int,
            columnCount: Int,
            horizontalPadding: Int,
            columnGap: Int = 0,
        ): Int {
            val cols = columnCount.coerceAtLeast(1)
            val gaps = columnGap * (cols - 1)
            return (maxWidth - horizontalPadding - gaps) / cols
        }
    }
}
