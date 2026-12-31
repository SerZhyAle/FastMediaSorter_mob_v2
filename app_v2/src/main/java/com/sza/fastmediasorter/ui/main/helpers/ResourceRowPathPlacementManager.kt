package com.sza.fastmediasorter.ui.main.helpers

import android.util.TypedValue
import android.view.View
import android.view.View.MeasureSpec
import android.widget.TextView
import androidx.constraintlayout.widget.ConstraintLayout
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.ItemResourceBinding
import com.sza.fastmediasorter.utils.widestUnbreakableRunPx
import kotlin.math.ceil

/**
 * Places a resource row's metadata column beside or below the name (S5412), and its address and
 * source chip beside or below that column (S5070).
 *
 * Evaluated during [ResourceRowLayout.onMeasure] directly from the row's width and each widget's
 * natural horizontal footprint rather than post-layout `left`/`right` coordinates, so RecyclerView
 * recycling and async status updates never leave narrow rows crushed or wait a frame to reflow.
 */
internal class ResourceRowPathPlacementManager(
    private val row: ItemResourceBinding,
) {

    private val rowLayout: ResourceRowLayout = row.rootLayout
    private val nameView: TextView = row.tvResourceName
    private val pathView: TextView = row.tvResourcePath
    private val typeView: TextView = row.tvResourceType
    private val iconView: View = row.ivResourceTypeIcon

    private val maxCountWidthPx: Int =
        rowLayout.resources.getDimensionPixelSize(R.dimen.resource_row_count_max_width)
    private val marginTinyPx: Int =
        rowLayout.resources.getDimensionPixelSize(R.dimen.margin_tiny)
    private val minNameColumnPx: Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        MIN_NAME_COLUMN_DP,
        rowLayout.resources.displayMetrics,
    ).toInt()

    private var metaBelowName = false
    private var pathBelowMeta = false
    private var chipBelowMeta = false
    private var chipFullWidth = false

    fun attach() {
        rowLayout.placementManager = this
    }

    /**
     * Updates row constraints for [rowWidth] during measure. Returns `true` when any constraint
     * changed and the host [ConstraintLayout] should re-solve.
     */
    fun updateForWidth(rowWidth: Int): Boolean {
        if (rowWidth <= 0) return false
        val budget = computeWidthBudget(rowWidth)
        val metaChanged = applyMetaColumnPlacement(budget)
        val pathChanged = applyPathPlacement(budget)
        val chipChanged = applyTypeChipPlacement(budget)
        return metaChanged || pathChanged || chipChanged
    }

    private fun applyMetaColumnPlacement(budget: WidthBudget): Boolean {
        val nameText = nameView.text?.toString().orEmpty()
        val besideMeta = budget.besideMetaFor(nameView)
        val besideActions = budget.besideActionsFor(nameView)
        val widestWord = nameView.widestUnbreakableRunPx(nameText)
        val fullNameWidth = nameView.paint.measureText(nameText)
        val below = budget.hasRightMeta && (
            widestWord > besideMeta ||
                (fullNameWidth > besideMeta && (fullNameWidth <= besideActions || besideMeta < minNameColumnPx))
            )
        if (below == metaBelowName) return false
        metaBelowName = below

        val belowName = if (below) R.id.tvResourceName else ConstraintLayout.LayoutParams.UNSET
        val besideName = if (below) ConstraintLayout.LayoutParams.UNSET else R.id.tvResourceName
        (nameView.layoutParams as ConstraintLayout.LayoutParams).apply {
            endToStart = if (below) R.id.barrierSideActionsStart else R.id.barrierNameEnd
        }
        (row.tvFileCount.layoutParams as ConstraintLayout.LayoutParams).apply {
            baselineToBaseline = besideName
            topToBottom = belowName
            // Constrain the stacked counter column to the right of the icon so a crowded status
            // strip wraps the count text instead of overlapping the icon.
            startToEnd = if (below) R.id.ivResourceTypeIcon else ConstraintLayout.LayoutParams.UNSET
            horizontalBias = if (below) END_BIAS else CENTER_BIAS
            topMargin = if (below) marginTinyPx else 0
        }
        statusWidgets().forEach { (widget, besideTopMargin) ->
            (widget.layoutParams as ConstraintLayout.LayoutParams).apply {
                topToTop = besideName
                topToBottom = belowName
                topMargin = if (below) marginTinyPx else besideTopMargin
            }
        }
        return true
    }

    private fun applyPathPlacement(budget: WidthBudget): Boolean {
        val pathVisible = pathView.visibility == View.VISIBLE
        val below = pathVisible && (
            metaBelowName ||
                pathView.paint.measureText(pathView.text?.toString().orEmpty()) > budget.besideMetaFor(pathView)
            )
        if (below == pathBelowMeta) return false
        pathBelowMeta = below

        (pathView.layoutParams as ConstraintLayout.LayoutParams).apply {
            topToBottom = if (below) R.id.barrierMetaBottom else R.id.tvResourceName
            endToStart = if (below) R.id.barrierSideActionsStart else R.id.barrierRight
        }
        return true
    }

    private fun applyTypeChipPlacement(budget: WidthBudget): Boolean {
        val pathVisible = pathView.visibility == View.VISIBLE
        val chipOverflowsBesideMeta = typeView.visibility == View.VISIBLE &&
            measureTextViewNaturalWidth(typeView) > budget.besideMetaFor(typeView)
        val belowMeta = !pathVisible && (metaBelowName || chipOverflowsBesideMeta)
        val fullWidth = pathBelowMeta || belowMeta
        if (belowMeta == chipBelowMeta && fullWidth == chipFullWidth) return false
        chipBelowMeta = belowMeta
        chipFullWidth = fullWidth

        (typeView.layoutParams as ConstraintLayout.LayoutParams).apply {
            topToBottom = if (belowMeta) R.id.barrierMetaBottom else R.id.tvResourcePath
            endToStart = if (fullWidth) R.id.barrierSideActionsStart else R.id.barrierRight
        }
        return true
    }

    private fun computeWidthBudget(rowWidth: Int): WidthBudget {
        val innerWidth = (rowWidth - rowLayout.paddingStart - rowLayout.paddingEnd).coerceAtLeast(0)
        val iconFootprint = widgetHorizontalFootprint(iconView)
        val sideActionsWidth = sideActionViews().sumOf(::widgetHorizontalFootprint)
        val statusWidth = statusWidgets().sumOf { (widget, _) -> widgetHorizontalFootprint(widget) }
        val fileCountWidth = if (row.tvFileCount.visibility != View.GONE) {
            val natural = minOf(measureTextViewNaturalWidth(row.tvFileCount), maxCountWidthPx)
            natural + horizontalMargins(row.tvFileCount)
        } else {
            0
        }
        val mediaTypesWidth = if (row.tvMediaTypes.visibility != View.GONE) {
            measureTextViewNaturalWidth(row.tvMediaTypes) + horizontalMargins(row.tvMediaTypes)
        } else {
            0
        }
        val counterColumnWidth = maxOf(fileCountWidth, mediaTypesWidth)
        val rightClusterWidth = sideActionsWidth + statusWidth + counterColumnWidth
        return WidthBudget(
            innerWidth = innerWidth,
            iconFootprint = iconFootprint,
            sideActionsWidth = sideActionsWidth,
            rightClusterWidth = rightClusterWidth,
            hasRightMeta = statusWidth > 0 || counterColumnWidth > 0,
        )
    }

    private fun widgetHorizontalFootprint(view: View): Int {
        if (view.visibility == View.GONE) return 0
        val params = view.layoutParams as? ConstraintLayout.LayoutParams
        val width = when {
            params != null && params.width > 0 -> params.width
            view is TextView -> measureTextViewNaturalWidth(view)
            else -> {
                val spec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
                view.measure(spec, spec)
                view.measuredWidth
            }
        }
        return width + horizontalMargins(view)
    }

    private fun measureTextViewNaturalWidth(view: TextView): Int {
        val text = view.text?.toString().orEmpty()
        val textWidth = ceil(view.paint.measureText(text)).toInt()
        return textWidth + view.totalPaddingLeft + view.totalPaddingRight
    }

    private fun horizontalMargins(view: View): Int {
        val params = view.layoutParams as? ConstraintLayout.LayoutParams ?: return 0
        return params.marginStart + params.marginEnd
    }

    private fun sideActionViews(): List<View> = listOf(
        row.layoutInlineActions,
        row.ivDragHandle,
        row.btnMoreActions,
    )

    private fun statusWidgets(): List<Pair<View, Int>> = listOf(
        row.tvDestinationBadge to 0,
        row.tvDestinationMark to 0,
        row.ivPinProtected to marginTinyPx,
        row.tvWritableIndicator to marginTinyPx,
        row.tvAvailabilityIndicator to 0,
    )

    private data class WidthBudget(
        val innerWidth: Int,
        val iconFootprint: Int,
        val sideActionsWidth: Int,
        val rightClusterWidth: Int,
        val hasRightMeta: Boolean,
    ) {
        fun besideMetaFor(textView: TextView): Int =
            availableTextWidth(innerWidth - iconFootprint - rightClusterWidth, textView)

        fun besideActionsFor(textView: TextView): Int =
            availableTextWidth(innerWidth - iconFootprint - sideActionsWidth, textView)

        private fun availableTextWidth(slot: Int, textView: TextView): Int {
            val params = textView.layoutParams as ConstraintLayout.LayoutParams
            return slot - params.marginStart - params.marginEnd -
                textView.totalPaddingLeft - textView.totalPaddingRight
        }
    }

    private companion object {
        const val MIN_NAME_COLUMN_DP = 120f
        const val CENTER_BIAS = 0.5f
        const val END_BIAS = 1.0f
    }
}
