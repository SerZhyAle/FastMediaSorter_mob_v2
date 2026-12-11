package com.sza.fastmediasorter.ui.common.widget

import android.content.Context
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.core.view.GravityCompat
import com.sza.fastmediasorter.R

/**
 * Lays settings group cards out in columns (S1161, S5255).
 *
 * The count starts from [R.integer.settings_group_columns] - 1 in portrait, 2 in landscape - and
 * grows with the content width up to [R.integer.settings_group_max_columns], so a wide VR or
 * desktop window gets narrow group cards whose label and value pairs stay readable with one head
 * movement. A collapsed group card takes one column; an expanded one - or any child that is not a
 * group card - spans the whole row, and [SettingsGroupRowPolicy] keeps every tile in its column
 * (S5359). A card whose header is hidden takes no slot. The span is read from the live view tree during measure
 * instead of being pushed in by a listener, so this layout never competes for
 * [CollapsibleSectionHeader.setOnExpandedChangeListener], which holds a single listener already
 * owned by `CollapsibleSectionsManager`.
 *
 * The column count is re-read on every measure pass, which is what makes rotation free: the settings
 * screen absorbs configuration changes itself, so `layout-land` never re-applies and a plain
 * `requestLayout()` is enough to pick up the new value.
 */
class SettingsGroupsGridLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : ViewGroup(context, attrs, defStyleAttr) {

    /** Measured placements replayed in [onLayout]; reused across passes to avoid per-frame garbage. */
    private val placements = ArrayList<Placement>()

    private val visibleChildren = ArrayList<View>()

    private val hiddenCards = ArrayList<View>()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val widthSize = MeasureSpec.getSize(widthMeasureSpec)
        val contentWidth = (widthSize - paddingLeft - paddingRight).coerceAtLeast(0)
        val columns = resolveColumns(contentWidth)
        val columnWidths = splitWidth(contentWidth, columns)

        val rowGap = resources.getDimensionPixelSize(R.dimen.settings_margin_standard)

        placements.clear()
        collectVisibleChildren()

        var bottom = paddingTop
        var previousWasGroupCard = false
        var index = 0
        while (index < visibleChildren.size) {
            val child = visibleChildren[index]
            val groupCard = findGroupHeader(child) != null
            if (columns == 1 || !groupCard) {
                if (previousWasGroupCard && groupCard) bottom += rowGap
                bottom = placeFullSpan(child, bottom, contentWidth)
                previousWasGroupCard = groupCard
                index++
            } else {
                if (previousWasGroupCard) bottom += rowGap
                val runEnd = findRunEnd(index)
                bottom = placeRun(visibleChildren.subList(index, runEnd), bottom, columnWidths, rowGap)
                previousWasGroupCard = true
                index = runEnd
            }
        }
        val height = resolveSize(bottom + paddingBottom, heightMeasureSpec)
        setMeasuredDimension(resolveSize(widthSize, widthMeasureSpec), height)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        // A card hidden after it was laid out would otherwise keep drawing at its old bounds.
        hiddenCards.forEach { it.layout(0, 0, 0, 0) }
        placements.forEach { placement ->
            placement.child.layout(
                placement.left,
                placement.top,
                placement.left + placement.child.measuredWidth,
                placement.top + placement.child.measuredHeight,
            )
        }
    }

    private fun collectVisibleChildren() {
        visibleChildren.clear()
        hiddenCards.clear()
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility == GONE) continue
            // A tab drops a section by hiding its header, which leaves the empty card around it.
            if (findGroupHeader(child)?.visibility == GONE) hiddenCards.add(child) else visibleChildren.add(child)
        }
    }

    /**
     * Column count for the content width, delegated to [SettingsGroupColumnPolicy] (S5255).
     *
     * The resource integer states what the orientation asks for - 1 in portrait, 2 in landscape
     * (S1161) - and the policy grows the count with the window up to
     * [R.integer.settings_group_max_columns] so a wide VR or desktop window gets narrow group
     * cards instead of two huge ones. A count whose columns would be narrower than
     * [R.dimen.settings_group_min_column_width] degrades one step at a time, down to 1, instead of
     * collapsing straight to a single column the way the old all-or-nothing veto did.
     */
    private fun resolveColumns(contentWidth: Int): Int {
        val requested = resources.getInteger(R.integer.settings_group_columns).coerceAtLeast(1)
        val maxColumns = resources.getInteger(R.integer.settings_group_max_columns).coerceAtLeast(1)
        val minColumnWidth = resources.getDimensionPixelSize(R.dimen.settings_group_min_column_width)
        val columns = SettingsGroupColumnPolicy.resolveColumns(contentWidth, minColumnWidth, requested, maxColumns)
        return columns
    }

    /** Splits [contentWidth] evenly, handing the rounding remainder to the last column. */
    private fun splitWidth(contentWidth: Int, columns: Int): IntArray {
        val base = contentWidth / columns
        return IntArray(columns) { index ->
            if (index == columns - 1) contentWidth - base * (columns - 1) else base
        }
    }

    /** Index one past the last consecutive group card starting at [start]. */
    private fun findRunEnd(start: Int): Int {
        var end = start
        while (end < visibleChildren.size && findGroupHeader(visibleChildren[end]) != null) end++
        return end
    }

    private fun placeFullSpan(child: View, top: Int, contentWidth: Int): Int {
        val params = child.layoutParams as MarginLayoutParams
        val available = contentWidth - params.leftMargin - params.rightMargin
        measureChildToWidth(child, available)
        val left = paddingLeft + params.leftMargin + horizontalOffset(child, params, available)
        placements.add(Placement(child, left, top + params.topMargin))
        return top + params.topMargin + child.measuredHeight + params.bottomMargin
    }

    /** Places a run of group cards in the rows [SettingsGroupRowPolicy] arranges them into. */
    private fun placeRun(cards: List<View>, top: Int, columnWidths: IntArray, rowGap: Int): Int {
        val expanded = cards.map { findGroupHeader(it)?.isExpanded() == true }
        var rowTop = top
        SettingsGroupRowPolicy.arrange(expanded, columnWidths.size).forEachIndexed { row, cells ->
            if (row > 0) rowTop += rowGap
            val first = cells.first()
            rowTop = if (first.column == SettingsGroupRowPolicy.FULL_WIDTH) {
                val contentWidth = columnWidths.sum()
                placeFullSpan(cards[first.index], rowTop, contentWidth)
            } else {
                rowTop + placeCells(cards, cells, rowTop, columnWidths)
            }
        }
        return rowTop
    }

    /**
     * Places one row of collapsed cards and returns its height, top margin included.
     *
     * The whole row shares one top line set by its largest top margin. A card with its own margin
     * (the Images card) would otherwise sit lower than the headers beside it.
     */
    private fun placeCells(
        cards: List<View>,
        cells: List<SettingsGroupRowPolicy.Cell>,
        rowTop: Int,
        columnWidths: IntArray,
    ): Int {
        val topMargin = cells.maxOf { (cards[it.index].layoutParams as MarginLayoutParams).topMargin }
        val lineTop = rowTop + topMargin
        var rowHeight = 0
        cells.forEach { cell ->
            val child = cards[cell.index]
            val params = child.layoutParams as MarginLayoutParams
            val available = columnWidths[cell.column] - params.leftMargin - params.rightMargin
            measureChildToWidth(child, available)
            val columnLeft = paddingLeft + columnWidths.take(cell.column).sum()
            val childLeft = columnLeft + params.leftMargin + horizontalOffset(child, params, available)
            placements.add(Placement(child, childLeft, lineTop))
            rowHeight = maxOf(rowHeight, child.measuredHeight + params.bottomMargin)
        }
        return topMargin + rowHeight
    }

    /**
     * Honours the child's own `layout_width` (S2789). A group card asks for the full column and is
     * measured EXACTLY as before; a child that asked to wrap - the section reset buttons and the
     * default-app launchers - is measured AT_MOST, so it ends up as wide as its own label instead of
     * being stretched across the tab.
     */
    private fun measureChildToWidth(child: View, availableWidth: Int) {
        val widthMode = if (child.layoutParams.width == LayoutParams.WRAP_CONTENT) {
            MeasureSpec.AT_MOST
        } else {
            MeasureSpec.EXACTLY
        }
        child.measure(
            MeasureSpec.makeMeasureSpec(availableWidth.coerceAtLeast(0), widthMode),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
        )
    }

    /**
     * Where a wrapped child sits in the slack it left. The children were moved here out of a vertical
     * LinearLayout, so their `android:layout_gravity` survives on their LayoutParams and stays the
     * single place a tab layout states whether a narrow button belongs at the start, centre or end.
     */
    private fun horizontalOffset(child: View, params: MarginLayoutParams, availableWidth: Int): Int {
        val slack = availableWidth - child.measuredWidth
        if (slack <= 0) return 0
        val gravity = (params as? LinearLayout.LayoutParams)?.gravity ?: Gravity.NO_GRAVITY
        val absolute = GravityCompat.getAbsoluteGravity(gravity, layoutDirection)
        return when (absolute and Gravity.HORIZONTAL_GRAVITY_MASK) {
            Gravity.CENTER_HORIZONTAL -> slack / 2
            Gravity.RIGHT -> slack
            else -> 0
        }
    }

    override fun generateDefaultLayoutParams(): LayoutParams =
        MarginLayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)

    override fun generateLayoutParams(attrs: AttributeSet?): LayoutParams =
        MarginLayoutParams(context, attrs)

    override fun generateLayoutParams(p: LayoutParams?): LayoutParams = MarginLayoutParams(p)

    override fun checkLayoutParams(p: LayoutParams?): Boolean = p is MarginLayoutParams

    private class Placement(val child: View, val left: Int, val top: Int)

    companion object {
        /** A card nests its header two levels down; this stops the search entering section content. */
        private const val HEADER_SEARCH_MAX_DEPTH = 3

        /**
         * Returns the group header owned by [view], or `null` when [view] is not a group card.
         *
         * Shared with the installer so "what counts as a group card" has exactly one definition.
         */
        fun findGroupHeader(
            view: View,
            depth: Int = HEADER_SEARCH_MAX_DEPTH,
        ): CollapsibleSectionHeader? {
            if (view is CollapsibleSectionHeader) return view
            if (depth == 0 || view !is ViewGroup) return null
            for (i in 0 until view.childCount) {
                findGroupHeader(view.getChildAt(i), depth - 1)?.let { return it }
            }
            return null
        }
    }
}
