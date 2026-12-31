package com.sza.fastmediasorter.ui.common.widget

import android.content.Context
import android.util.AttributeSet
import android.view.ViewGroup
import androidx.core.view.children
import androidx.core.view.isVisible
import com.google.android.material.button.MaterialButtonToggleGroup

/**
 * A segmented button group that stacks when its buttons do not fit side by side, instead of squeezing and
 * cutting the last label (large font scales).
 */
class StackingToggleGroup(
    context: Context,
    attrs: AttributeSet?,
) : MaterialButtonToggleGroup(context, attrs) {

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED) {
            val room = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
            applyStacking(naturalRowWidth() > room)
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    private fun naturalRowWidth(): Int {
        val unbounded = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        return children.filter { it.isVisible }.sumOf { child ->
            child.measure(unbounded, unbounded)
            child.measuredWidth
        }
    }

    private fun applyStacking(stacked: Boolean) {
        orientation = if (stacked) VERTICAL else HORIZONTAL
        val width = if (stacked) ViewGroup.LayoutParams.MATCH_PARENT else ViewGroup.LayoutParams.WRAP_CONTENT
        // A wrap_content column gives every match_parent button the width of the widest one.
        children.forEach { it.layoutParams.width = width }
    }
}
