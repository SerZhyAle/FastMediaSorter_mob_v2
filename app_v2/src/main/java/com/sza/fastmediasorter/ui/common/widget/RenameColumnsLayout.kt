package com.sza.fastmediasorter.ui.common.widget

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import androidx.core.view.children
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import com.sza.fastmediasorter.R

/**
 * The two-column body of the landscape rename dialog. Children, in order: the title row, the source line,
 * the scrolling field area and the Cancel/Apply row.
 *
 * With room, the title and the source line stand beside the field, which has the buttons under it. When the
 * window is too short for a whole field above the buttons (soft keyboard up on a phone), the buttons move under
 * the title so the field takes the whole height, the source line is shown whole or left out, and the vertical
 * padding yields.
 */
class RenameColumnsLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : ViewGroup(context, attrs, defStyleAttr) {

    private val columnGap = resources.getDimensionPixelSize(R.dimen.padding_large)
    private val headingGap = resources.getDimensionPixelSize(R.dimen.padding_normal)
    private val actionsGap = resources.getDimensionPixelSize(R.dimen.margin_small)

    private var isCompact = false
    private var isSourceShown = true
    private var leftWidth = 0
    private var verticalPad = 0

    private val title: View get() = getChildAt(TITLE)
    private val source: View get() = getChildAt(SOURCE)
    private val fieldArea: View get() = getChildAt(FIELD)
    private val actions: View get() = getChildAt(ACTIONS)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val inner = (width - paddingLeft - paddingRight).coerceAtLeast(0)
        val available = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) {
            Int.MAX_VALUE
        } else {
            MeasureSpec.getSize(heightMeasureSpec)
        }
        title.measure(unbounded(), unbounded())
        actions.measure(atMost(inner), unbounded())
        val roomyFieldWidth = (inner - roomyLeftWidth()).coerceAtLeast(0)
        fieldArea.measure(exactly(roomyFieldWidth), unbounded())
        val needed = paddingTop + paddingBottom + wholeFieldHeight() + actionsGap + actions.measuredHeight
        isCompact = needed > available
        val height = if (isCompact) measureCompact(inner, available) else measureRoomy(inner, available)
        setMeasuredDimension(width, height)
    }

    private fun roomyLeftWidth(): Int = maxOf(title.measuredWidth + columnGap, minimumWidth)

    /** Height of the single field, or of one row of the several-files list. */
    private fun wholeFieldHeight(): Int {
        val content = (fieldArea as ViewGroup).getChildAt(0) as ViewGroup
        val shown = content.children.firstOrNull { it.isVisible } ?: return fieldArea.measuredHeight
        val row = (shown as? RecyclerView)?.getChildAt(0) ?: shown
        return minOf(row.measuredHeight, fieldArea.measuredHeight)
    }

    private fun measureRoomy(inner: Int, available: Int): Int {
        leftWidth = roomyLeftWidth()
        isSourceShown = true
        verticalPad = paddingTop
        source.measure(exactly((leftWidth - columnGap).coerceAtLeast(0)), unbounded())
        val rightWidth = (inner - leftWidth).coerceAtLeast(0)
        actions.measure(atMost(rightWidth), unbounded())
        val padding = paddingTop + paddingBottom
        measureField(rightWidth, available - padding - actionsGap - actions.measuredHeight)
        val left = title.measuredHeight + headingGap + source.measuredHeight
        val right = fieldArea.measuredHeight + actionsGap + actions.measuredHeight
        return (maxOf(left, right) + padding).coerceAtMost(available)
    }

    private fun measureCompact(inner: Int, available: Int): Int {
        leftWidth = maxOf(maxOf(title.measuredWidth, actions.measuredWidth) + columnGap, minimumWidth)
        source.measure(exactly((leftWidth - columnGap).coerceAtLeast(0)), unbounded())
        val buttonsBlock = title.measuredHeight + actionsGap + actions.measuredHeight
        isSourceShown = buttonsBlock + source.measuredHeight <= available
        if (!isSourceShown) source.measure(exactly(0), exactly(0))
        measureField((inner - leftWidth).coerceAtLeast(0), available)
        val left = buttonsBlock + source.measuredHeight
        val content = maxOf(left, fieldArea.measuredHeight)
        verticalPad = ((available - content) / 2).coerceIn(0, paddingTop)
        return (content + verticalPad + verticalPad).coerceAtMost(available)
    }

    private fun measureField(width: Int, room: Int) {
        fieldArea.measure(exactly(width), unbounded())
        val height = fieldArea.measuredHeight.coerceAtMost(room.coerceAtLeast(0))
        fieldArea.measure(exactly(width), exactly(height))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val top = verticalPad
        place(title, offset = 0, top = top)
        var next = top + title.measuredHeight
        if (!isCompact) next += headingGap
        place(source, offset = 0, top = next)
        next += source.measuredHeight
        place(fieldArea, offset = leftWidth, top = top)
        if (isCompact) {
            place(actions, offset = 0, top = next + actionsGap)
        } else {
            val inner = width - paddingLeft - paddingRight
            place(actions, offset = inner - actions.measuredWidth, top = top + fieldArea.measuredHeight + actionsGap)
        }
    }

    /** [offset] is counted from the start edge, so right-to-left layouts mirror the columns. */
    private fun place(child: View, offset: Int, top: Int) {
        val left = if (layoutDirection == LAYOUT_DIRECTION_LTR) {
            paddingLeft + offset
        } else {
            width - paddingRight - offset - child.measuredWidth
        }
        child.layout(left, top, left + child.measuredWidth, top + child.measuredHeight)
    }

    private fun unbounded(): Int = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)

    private fun exactly(size: Int): Int = MeasureSpec.makeMeasureSpec(size, MeasureSpec.EXACTLY)

    private fun atMost(size: Int): Int = MeasureSpec.makeMeasureSpec(size, MeasureSpec.AT_MOST)

    private companion object {
        const val TITLE = 0
        const val SOURCE = 1
        const val FIELD = 2
        const val ACTIONS = 3
    }
}
