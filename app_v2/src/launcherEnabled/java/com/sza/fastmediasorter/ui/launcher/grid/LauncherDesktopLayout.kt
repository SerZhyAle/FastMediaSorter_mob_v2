package com.sza.fastmediasorter.ui.launcher.grid

import android.content.Context
import android.graphics.Rect
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.AbsSeekBar
import android.widget.EditText
import android.widget.TextView
import com.sza.fastmediasorter.R
import kotlin.math.floor

/**
 * S0404: the desktop canvas - a fixed 2D grid of square cells, addressed by (row, column).
 *
 * Deliberately not a RecyclerView (ADR-9). The persisted model is a canvas: cells carry `rowIndex`,
 * `colIndex`, `spanW` and `spanH`, gaps between them are meaningful, and a gadget claims a rectangle
 * of cells. No stock LayoutManager expresses that - GridLayoutManager understands horizontal spans
 * only and packs items in list order, which drops positions and gaps entirely. A desktop is dozens of
 * cells, not a feed, so recycling buys nothing and costs the 2D model.
 *
 * Height is the scroll axis: this layout lives inside a vertical scroll container and measures itself
 * to `contentRows * cellSize` (strategic §3.3 - one screen plus downward scroll, no desktop pages).
 *
 * Knows nothing about commands, gadgets or edit mode - it measures and places whatever children it is
 * given, using their [CellLayoutParams].
 */
class LauncherDesktopLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : ViewGroup(context, attrs, defStyleAttr) {

    /**
     * The column count resolved for the current width and density factor. Guarded against no-op
     * writes: this is fed from a Flow collector, and an unconditional requestLayout() in the setter
     * would re-enter layout on every emission.
     */
    var columns: Int = LauncherGridGeometry.MIN_COLUMNS
        set(value) {
            val safe = value.coerceAtLeast(1)
            if (field == safe) return
            field = safe
            requestLayout()
        }

    /** How many rows the canvas addresses - the grid a touch is resolved against, not its height. */
    var rows: Int = 1
        set(value) {
            val safe = value.coerceAtLeast(1)
            if (field == safe) return
            field = safe
            requestLayout()
        }

    /**
     * How many rows the content actually occupies - drives the measured height.
     *
     * S2660: this is deliberately NOT [rows]. At rest [rows] is floored to the rows a viewport covers,
     * rounded up (S1288, S2387), so that a long press below the last shortcut still resolves to a slot.
     * Sizing the canvas from that floor made it taller than the screen by the rounding remainder on
     * every desktop, which gave the scroll container real travel into empty space: the scroll thumb
     * showed itself and a vertical swipe was consumed before the desktop gesture could see it.
     */
    var contentRows: Int = 1
        set(value) {
            val safe = value.coerceAtLeast(1)
            if (field == safe) return
            field = safe
            requestLayout()
        }

    /**
     * FMSAND-6144: resting rows occupied solely by folded section drawers. Each such row is drawn at
     * [compactDrawerRowHeightPx] (capped by the square edge) while edit mode keeps it empty so every
     * drag, drop, resize and empty-slot square remains uniform.
     */
    var compactRowIndices: Set<Int> = emptySet()
        set(value) {
            if (field == value) return
            field = value
            requestLayout()
        }

    private val compactDrawerRowHeightPx =
        resources.getDimensionPixelSize(R.dimen.launcher_folded_drawer_row_height)

    /** A child's place on the canvas. The binder supplies these; nothing else needs to know a cell. */
    class CellLayoutParams(
        val row: Int,
        val col: Int,
        val spanW: Int,
        val spanH: Int,
        val packedSlotIndex: Int = 0,
        val packedSlotCount: Int = 0,
    ) : ViewGroup.LayoutParams(MATCH_PARENT, MATCH_PARENT)

    override fun generateDefaultLayoutParams(): LayoutParams = CellLayoutParams(0, 0, 1, 1)

    override fun checkLayoutParams(p: LayoutParams?): Boolean = p is CellLayoutParams

    override fun generateLayoutParams(p: LayoutParams?): LayoutParams = CellLayoutParams(0, 0, 1, 1)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val contentWidth = (width - paddingLeft - paddingRight).coerceAtLeast(0)
        val cellSize = cellSize(width)
        forEachCell { child, params ->
            val bounds = boundsOf(params, cellSize, contentWidth)
            child.measure(
                MeasureSpec.makeMeasureSpec(bounds.width, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(bounds.height, MeasureSpec.EXACTLY),
            )
        }
        val contentHeight = paddingTop + rowTopPx(contentRows, cellSize) + paddingBottom
        val minHeight = MeasureSpec.getSize(heightMeasureSpec)
        val height = when (MeasureSpec.getMode(heightMeasureSpec)) {
            MeasureSpec.EXACTLY -> minHeight
            MeasureSpec.AT_MOST -> contentHeight.coerceAtMost(minHeight)
            else -> contentHeight
        }
        setMeasuredDimension(width, maxOf(contentHeight, height))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val totalWidth = r - l
        val contentWidth = (totalWidth - paddingLeft - paddingRight).coerceAtLeast(0)
        val cellSize = cellSize(totalWidth)
        forEachCell { child, params ->
            val bounds = boundsOf(params, cellSize, contentWidth)
            val left = paddingLeft + bounds.left
            val top = paddingTop + bounds.top
            child.layout(left, top, left + bounds.width, top + bounds.height)
        }
    }

    /**
     * Maps a local pixel point to the (row, col) it falls in, clamped to the grid. A drag listener
     * attached to this view gets post-scroll local coordinates, so the caller passes them straight
     * through. The container owns this arithmetic on purpose: [cellSize] is private, and a second copy
     * at the call site is exactly the drift the phase-07 audit caught. Spans are 1x1 - a drop only needs
     * an anchor; the repository decides what happens when it is occupied.
     */
    fun cellAt(x: Float, y: Float): LauncherGridGeometry.CellFootprint {
        val cellSize = cellSize(width).coerceAtLeast(1)
        val col = ((x - paddingLeft) / cellSize).toInt()
        val row = rowAtLocalY(y - paddingTop, cellSize)
        return LauncherGridGeometry.footprint(row, col, spanW = 1, spanH = 1, columns = columns)
    }

    /**
     * S1466: where the last press went down, in this view's coordinates.
     *
     * Recorded here rather than by a touch listener on the container: a long-press callback is told that a
     * press happened and never where, and this is the one place every touch passes through on its way to a
     * child - including the presses that a cell goes on to consume.
     */
    var lastPressX: Float = 0f
        private set

    var lastPressY: Float = 0f
        private set

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            lastPressX = ev.x
            lastPressY = ev.y
        }
        // Nothing is intercepted - this only reads the point on the way past.
        return super.onInterceptTouchEvent(ev)
    }

    /**
     * S1466: the square a press landed on, or null when it landed past the grid.
     *
     * The unclamped sibling of [cellAt], and separate from it on purpose: a drop needs an anchor and is
     * right to be pulled back onto the grid, while a press decides where a *new* cell is created, and
     * clamping there would place the item somewhere the user did not point at.
     */
    fun slotAt(x: Float, y: Float): LauncherGridGeometry.Slot? {
        val cellSize = cellSize(width).coerceAtLeast(1)
        val colX = floor(x - paddingLeft).toInt()
        val row = rowAtLocalY(y - paddingTop, cellSize)
        return if (row < 0 || row >= rows || colX < 0) {
            null
        } else {
            val col = colX / cellSize
            LauncherGridGeometry.Slot(row = row, col = col).takeIf { col < columns }
        }
    }

    /**
     * FMSAND-6144: bottom padding in px that keeps only whole rows visible inside [viewportHeightPx],
     * accounting for compact folded-drawer rows in [compactRowIndices].
     */
    fun wholeVisibleBottomPaddingPx(viewportHeightPx: Int, cellSizePx: Int): Int {
        if (viewportHeightPx <= 0 || cellSizePx <= 0) return 0
        var sum = 0
        var fittedRows = 0
        while (true) {
            val nextHeight = rowHeightPx(fittedRows, cellSizePx)
            if (nextHeight <= 0 || sum + nextHeight > viewportHeightPx) break
            sum += nextHeight
            fittedRows += 1
        }
        return if (fittedRows > 0) viewportHeightPx - sum else 0
    }

    /** The current cell edge in px - the one authoritative size the resize gesture reads (S1093). */
    fun currentCellSize(): Int = cellSize(width)

    /** True when a screen coordinate lands on a rendered desktop cell or gadget. */
    fun hasChildAtScreenPosition(screenX: Float, screenY: Float): Boolean {
        val location = IntArray(2)
        getLocationOnScreen(location)
        val localX = screenX - location[0]
        val localY = screenY - location[1]
        return (0 until childCount).any { index ->
            getChildAt(index).let { child ->
                child.visibility == VISIBLE &&
                    localX >= child.left && localX < child.right &&
                    localY >= child.top && localY < child.bottom
            }
        }
    }

    /** True when a screen coordinate lands on a rendered gadget, whose child controls own gestures. */
    fun hasGadgetAtScreenPosition(screenX: Float, screenY: Float): Boolean =
        gadgetAtScreenPosition(screenX, screenY) != null

    /**
     * True when a gadget touch lands on a control that consumes horizontal drags itself:
     * WebView, seek bars, active or populated text editors, selected text, or horizontally scrollable views.
     */
    fun hasHorizontalGestureConsumerAtScreenPosition(screenX: Float, screenY: Float): Boolean {
        val gadgetCard = gadgetAtScreenPosition(screenX, screenY) ?: return false
        return hasHorizontalConsumerInSubtree(gadgetCard, screenX, screenY, IntArray(2))
    }

    /**
     * True when a horizontal desktop swipe may start at the given screen coordinate: either inside
     * [gridScroll] outside horizontal gesture consumers, or on the horizontal strip spanned by the
     * visible [pageIndicator] beneath the grid.
     */
    fun allowsHorizontalSwipeAtScreenPosition(
        gridScroll: View,
        pageIndicator: View,
        screenX: Float,
        screenY: Float,
    ): Boolean {
        val gridBounds = Rect()
        val x = screenX.toInt()
        val y = screenY.toInt()
        val indicatorBounds = Rect()
        return when {
            !gridScroll.getGlobalVisibleRect(gridBounds) -> false
            gridBounds.contains(x, y) -> !hasHorizontalGestureConsumerAtScreenPosition(screenX, screenY)
            else ->
                pageIndicator.visibility == VISIBLE &&
                    pageIndicator.getGlobalVisibleRect(indicatorBounds) &&
                    x in gridBounds.left until gridBounds.right &&
                    y in indicatorBounds.top until indicatorBounds.bottom
        }
    }

    private fun gadgetAtScreenPosition(screenX: Float, screenY: Float): View? {
        val location = IntArray(2)
        getLocationOnScreen(location)
        val localX = screenX - location[0]
        val localY = screenY - location[1]
        for (index in 0 until childCount) {
            val child = getChildAt(index)
            val isGadget = child.id == R.id.cardLauncherGadget && child.visibility == VISIBLE
            val inBounds = localX >= child.left && localX < child.right &&
                localY >= child.top && localY < child.bottom
            if (isGadget && inBounds) {
                return child
            }
        }
        return null
    }

    private fun hasHorizontalConsumerInSubtree(
        view: View,
        screenX: Float,
        screenY: Float,
        location: IntArray,
    ): Boolean {
        if (view.visibility != VISIBLE || !containsScreenPoint(view, screenX, screenY, location)) {
            return false
        }
        val childHit = view is ViewGroup && (view.childCount - 1 downTo 0).any { index ->
            hasHorizontalConsumerInSubtree(view.getChildAt(index), screenX, screenY, location)
        }
        return childHit || ownsHorizontalTouch(view)
    }

    private fun containsScreenPoint(
        view: View,
        screenX: Float,
        screenY: Float,
        location: IntArray,
    ): Boolean {
        view.getLocationOnScreen(location)
        val left = location[0].toFloat()
        val top = location[1].toFloat()
        return screenX >= left && screenX < left + view.width &&
            screenY >= top && screenY < top + view.height
    }

    private fun ownsHorizontalTouch(view: View): Boolean = when {
        view is WebView -> true
        view is AbsSeekBar -> true
        view is EditText -> view.isFocused || !view.text.isNullOrEmpty()
        view is TextView && view.hasSelection() -> true
        else -> view.canScrollHorizontally(-1) || view.canScrollHorizontally(1)
    }

    private fun rowHeightPx(row: Int, cellSize: Int): Int =
        if (row in compactRowIndices) minOf(cellSize, compactDrawerRowHeightPx) else cellSize

    private fun rowTopPx(row: Int, cellSize: Int): Int {
        var total = 0
        val safeRow = row.coerceAtLeast(0)
        for (index in 0 until safeRow) {
            total += rowHeightPx(index, cellSize)
        }
        return total
    }

    private fun spanHeightPx(row: Int, spanH: Int, cellSize: Int): Int {
        var total = 0
        val start = row.coerceAtLeast(0)
        val count = spanH.coerceAtLeast(1)
        for (offset in 0 until count) {
            total += rowHeightPx(start + offset, cellSize)
        }
        return total
    }

    private fun rowAtLocalY(localY: Float, cellSize: Int): Int {
        if (localY < 0f || cellSize <= 0) return -1
        var yTop = 0f
        var row = 0
        var resolvedRow = rows
        while (row < rows) {
            val height = rowHeightPx(row, cellSize).toFloat()
            if (localY < yTop + height) {
                resolvedRow = row
                break
            }
            yTop += height
            row += 1
        }
        return resolvedRow
    }

    private fun cellSize(totalWidth: Int): Int =
        LauncherGridGeometry.cellSizePx(totalWidth - paddingLeft - paddingRight, columns)

    private fun boundsOf(
        params: CellLayoutParams,
        cellSize: Int,
        contentWidthPx: Int,
    ): LauncherGridGeometry.CellBounds {
        if (params.packedSlotCount > 0) {
            val left = (contentWidthPx * params.packedSlotIndex) / params.packedSlotCount
            val right = (contentWidthPx * (params.packedSlotIndex + 1)) / params.packedSlotCount
            return LauncherGridGeometry.CellBounds(
                left = left,
                top = rowTopPx(params.row, cellSize),
                width = (right - left).coerceAtLeast(1),
                height = spanHeightPx(params.row, params.spanH, cellSize),
            )
        }
        val footprint = LauncherGridGeometry.footprint(params.row, params.col, params.spanW, params.spanH, columns)
        return LauncherGridGeometry.CellBounds(
            left = footprint.col * cellSize,
            top = rowTopPx(footprint.row, cellSize),
            width = footprint.spanW * cellSize,
            height = spanHeightPx(footprint.row, footprint.spanH, cellSize),
        )
    }

    private inline fun forEachCell(action: (View, CellLayoutParams) -> Unit) {
        for (index in 0 until childCount) {
            val child = getChildAt(index)
            val params = child.layoutParams as? CellLayoutParams
            // A GONE child or a foreign LayoutParams (never expected) is simply skipped.
            if (child.visibility != GONE && params != null) action(child, params)
        }
    }
}
