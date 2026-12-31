package com.sza.fastmediasorter.ui.common.widget

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import kotlin.math.ceil

/**
 * A dialog title and the group of buttons beside it. They share one line while the title's longest
 * word fits the room the buttons leave; otherwise the title takes the whole line and the buttons move
 * under it, because a TextView narrower than a word splits that word (large font scales).
 *
 * Expects exactly two children: the title [TextView], then the buttons group.
 */
class WordSafeTitleRow @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : ViewGroup(context, attrs, defStyleAttr) {

    private var isStacked = false

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val title = getChildAt(0) as TextView
        val actions = getChildAt(1)
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val inner = (width - paddingLeft - paddingRight).coerceAtLeast(0)
        val unbounded = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        actions.measure(MeasureSpec.makeMeasureSpec(inner, MeasureSpec.AT_MOST), unbounded)
        val besideButtons = (inner - actions.measuredWidth).coerceAtLeast(0)
        isStacked = longestWordWidth(title) > besideButtons - title.paddingLeft - title.paddingRight
        val titleWidth = if (isStacked) inner else besideButtons
        title.measure(MeasureSpec.makeMeasureSpec(titleWidth, MeasureSpec.EXACTLY), unbounded)
        val content = if (isStacked) {
            title.measuredHeight + actions.measuredHeight
        } else {
            maxOf(title.measuredHeight, actions.measuredHeight)
        }
        setMeasuredDimension(width, content + paddingTop + paddingBottom)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val title = getChildAt(0)
        val actions = getChildAt(1)
        val height = b - t - paddingTop - paddingBottom
        val titleTop = if (isStacked) 0 else (height - title.measuredHeight) / 2
        val actionsTop = if (isStacked) title.measuredHeight else (height - actions.measuredHeight) / 2
        place(title, atStart = true, top = paddingTop + titleTop)
        place(actions, atStart = false, top = paddingTop + actionsTop)
    }

    private fun place(child: View, atStart: Boolean, top: Int) {
        val onLeft = atStart == (layoutDirection == LAYOUT_DIRECTION_LTR)
        val left = if (onLeft) paddingLeft else width - paddingRight - child.measuredWidth
        child.layout(left, top, left + child.measuredWidth, top + child.measuredHeight)
    }

    private fun longestWordWidth(title: TextView): Int =
        title.text.toString().split(' ').maxOf { ceil(title.paint.measureText(it)).toInt() }
}
