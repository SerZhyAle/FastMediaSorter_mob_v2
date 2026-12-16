package com.sza.fastmediasorter.ui.remotecontrol.helpers

import android.content.Context
import android.view.View
import android.view.ViewGroup

/** Wraps controls across lines without horizontal scrolling on narrow 360dp widths. */
internal class WrappingButtonRow(
    context: Context,
    private val gapPx: Int,
) : ViewGroup(context) {

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val maxWidth = MeasureSpec.getSize(widthMeasureSpec)
        val available = (maxWidth - paddingLeft - paddingRight).coerceAtLeast(0)
        var x = 0
        var y = paddingTop
        var rowHeight = 0
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility == View.GONE) continue
            val isFullRow = child.layoutParams?.width == LayoutParams.MATCH_PARENT
            if (isFullRow) {
                val fullSpec = MeasureSpec.makeMeasureSpec(available, MeasureSpec.EXACTLY)
                child.measure(fullSpec, getChildMeasureSpec(heightMeasureSpec, 0, child.layoutParams.height))
            } else {
                measureChild(child, widthMeasureSpec, heightMeasureSpec)
            }
            val cw = child.measuredWidth
            val ch = child.measuredHeight
            if (x > 0 && (isFullRow || x + cw > available)) {
                x = 0
                y += rowHeight + gapPx
                rowHeight = 0
            }
            if (isFullRow) {
                y += ch + gapPx
                x = 0
                rowHeight = 0
            } else {
                x += cw + gapPx
                rowHeight = maxOf(rowHeight, ch)
            }
        }
        val totalHeight = y + rowHeight + paddingBottom
        setMeasuredDimension(maxWidth, resolveSize(totalHeight, heightMeasureSpec))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val available = (r - l - paddingLeft - paddingRight).coerceAtLeast(0)
        var x = paddingLeft
        var y = paddingTop
        var rowHeight = 0
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility == View.GONE) continue
            val isFullRow = child.layoutParams?.width == LayoutParams.MATCH_PARENT
            val cw = child.measuredWidth
            val ch = child.measuredHeight
            if (x > paddingLeft && (isFullRow || x - paddingLeft + cw > available)) {
                x = paddingLeft
                y += rowHeight + gapPx
                rowHeight = 0
            }
            child.layout(x, y, x + cw, y + ch)
            if (isFullRow) {
                y += ch + gapPx
                x = paddingLeft
                rowHeight = 0
            } else {
                x += cw + gapPx
                rowHeight = maxOf(rowHeight, ch)
            }
        }
    }
}
