package com.sza.fastmediasorter.ui.common.widget

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.children
import androidx.core.view.isVisible
import androidx.core.view.marginEnd
import androidx.core.view.marginStart
import com.sza.fastmediasorter.utils.widestUnbreakableRunPx

/**
 * A horizontal row of weighted buttons that becomes a column when a button's share of the row is narrower
 * than the longest word of its label, which a TextView would otherwise split (large font scales).
 */
class WordSafeButtonRow @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : LinearLayout(context, attrs) {

    /** Width and weight of every child as the layout declared them, restored when the row fits again. */
    private val declared: List<Pair<Int, Float>> by lazy {
        children.map { child ->
            val params = child.layoutParams as LayoutParams
            params.width to params.weight
        }.toList()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED) {
            applyStacking(!fitsOneRow(MeasureSpec.getSize(widthMeasureSpec)))
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    private fun fitsOneRow(width: Int): Boolean {
        val unbounded = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        var room = width - paddingLeft - paddingRight
        var totalWeight = 0f
        val weighted = mutableListOf<Pair<View, Float>>()
        children.forEachIndexed { index, child ->
            if (!child.isVisible) return@forEachIndexed
            val weight = declared[index].second
            room -= child.marginStart + child.marginEnd
            if (weight > 0f) {
                totalWeight += weight
                weighted += child to weight
            } else {
                child.measure(unbounded, unbounded)
                room -= child.measuredWidth
            }
        }
        return weighted.all { (child, weight) ->
            child !is TextView || child.widestUnbreakableRunPx() <= room * weight / totalWeight
        }
    }

    private fun applyStacking(stacked: Boolean) {
        orientation = if (stacked) VERTICAL else HORIZONTAL
        children.forEachIndexed { index, child ->
            val (width, weight) = declared[index]
            val params = child.layoutParams as LayoutParams
            params.width = if (stacked && weight > 0f) LayoutParams.MATCH_PARENT else width
            params.weight = if (stacked) 0f else weight
        }
    }
}
