package com.sza.fastmediasorter.ui.remotecontrol.helpers

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import androidx.core.view.doOnDetach
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.ui.common.widget.ColumnFlowLayout
import com.sza.fastmediasorter.ui.common.widget.SettingsGroupRowPolicy
import com.sza.fastmediasorter.ui.common.widget.SettingsGroupsGridLayout

/**
 * Responsive multi-column tile grid for External control devices.
 *
 * Packs fixed tiles (C1) and collapsed collapsible cards (T3) into responsive columns computed from
 * [minTileWidthDp] up to [maxColumns], while letting any expanded collapsible card span full width
 * at its exact position via [SettingsGroupRowPolicy].
 */
internal class ExternalControlTileGridLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : ViewGroup(context, attrs, defStyleAttr) {

    var minTileWidthDp: Int = DEFAULT_MIN_TILE_WIDTH_DP
        set(value) {
            val clamped = value.coerceAtLeast(MIN_ALLOWED_TILE_DP)
            if (field != clamped) {
                field = clamped
                requestLayout()
            }
        }

    var maxColumns: Int = DEFAULT_MAX_COLUMNS
        set(value) {
            val clamped = value.coerceAtLeast(1)
            if (field != clamped) {
                field = clamped
                requestLayout()
            }
        }

    private val gapPx = resources.getDimensionPixelSize(R.dimen.margin_small) * DOUBLE_GAP_MULTIPLIER
    private val placements = ArrayList<Placement>()
    private val visibleChildren = ArrayList<View>()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val totalWidth = MeasureSpec.getSize(widthMeasureSpec)
        val contentWidth = (totalWidth - paddingLeft - paddingRight).coerceAtLeast(0)
        val minTilePx = (minTileWidthDp * resources.displayMetrics.density).toInt().coerceAtLeast(1)
        val columns = ExternalControlUiPolicy.resolveTileColumns(contentWidth, minTilePx, maxColumns)
        val tileWidth = ((contentWidth - gapPx * (columns - 1)) / columns).coerceAtLeast(0)

        placements.clear()
        visibleChildren.clear()
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility != GONE) visibleChildren.add(child)
        }

        val expandedFlags = visibleChildren.map { child ->
            SettingsGroupsGridLayout.findGroupHeader(child)?.isExpanded() == true
        }

        val isRtl = layoutDirection == LAYOUT_DIRECTION_RTL
        var rowTop = paddingTop
        val rows = SettingsGroupRowPolicy.arrange(expandedFlags, columns)
        rows.forEachIndexed { rowIndex, cells ->
            if (rowIndex > 0) rowTop += gapPx
            val first = cells.first()
            rowTop = if (first.column == SettingsGroupRowPolicy.FULL_WIDTH) {
                placeFullWidth(visibleChildren[first.index], rowTop, contentWidth)
            } else {
                placeTileRow(cells, rowTop, columns, tileWidth, isRtl)
            }
        }

        val totalHeight = rowTop + paddingBottom
        setMeasuredDimension(resolveSize(totalWidth, widthMeasureSpec), resolveSize(totalHeight, heightMeasureSpec))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        placements.forEach { placement ->
            placement.child.layout(
                placement.left,
                placement.top,
                placement.left + placement.child.measuredWidth,
                placement.top + placement.child.measuredHeight,
            )
        }
    }

    private fun placeFullWidth(child: View, top: Int, contentWidth: Int): Int {
        child.measure(
            MeasureSpec.makeMeasureSpec(contentWidth, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
        )
        placements.add(Placement(child, paddingLeft, top))
        return top + child.measuredHeight
    }

    private fun placeTileRow(
        cells: List<SettingsGroupRowPolicy.Cell>,
        top: Int,
        columns: Int,
        tileWidth: Int,
        isRtl: Boolean,
    ): Int {
        var maxHeight = 0
        cells.forEach { cell ->
            val child = visibleChildren[cell.index]
            child.measure(
                MeasureSpec.makeMeasureSpec(tileWidth, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
            )
            maxHeight = maxOf(maxHeight, child.measuredHeight)
        }
        // Re-measure tiles in the same row to a shared height so adjacent cards align cleanly at the bottom.
        if (cells.size > 1 && maxHeight > 0) {
            cells.forEach { cell ->
                val child = visibleChildren[cell.index]
                if (child.measuredHeight != maxHeight) {
                    child.measure(
                        MeasureSpec.makeMeasureSpec(tileWidth, MeasureSpec.EXACTLY),
                        MeasureSpec.makeMeasureSpec(maxHeight, MeasureSpec.EXACTLY),
                    )
                }
            }
        }
        cells.forEach { cell ->
            val visualCol = if (isRtl) (columns - 1 - cell.column) else cell.column
            val left = paddingLeft + visualCol * (tileWidth + gapPx)
            placements.add(Placement(visibleChildren[cell.index], left, top))
        }
        return top + maxHeight
    }

    private class Placement(val child: View, val left: Int, val top: Int)

    private companion object {
        const val DEFAULT_MIN_TILE_WIDTH_DP = 160
        const val MIN_ALLOWED_TILE_DP = 100
        const val DEFAULT_MAX_COLUMNS = 3
        const val DOUBLE_GAP_MULTIPLIER = 2
    }
}

/** Switches a [ColumnFlowLayout] between 1 and [wideColumns] at [wideMinDp], removing its listener on detach. */
internal fun ColumnFlowLayout.attachResponsiveColumns(wideMinDp: Int, wideColumns: Int) {
    val widePx = (wideMinDp * resources.displayMetrics.density).toInt()
    val listener = View.OnLayoutChangeListener { view, _, _, _, _, _, _, _, _ ->
        columnCount = if (view.width >= widePx) wideColumns else 1
    }
    addOnLayoutChangeListener(listener)
    doOnDetach { it.removeOnLayoutChangeListener(listener) }
}
