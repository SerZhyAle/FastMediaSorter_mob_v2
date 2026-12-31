package com.sza.fastmediasorter.ui.launcher.helpers

import android.graphics.Rect
import android.view.View
import android.widget.FrameLayout
import android.widget.ListAdapter
import android.widget.ListPopupWindow
import com.sza.fastmediasorter.utils.tvOverscanInsets

/**
 * Moves a tile menu over its own tile when it fits neither under nor above it. The platform otherwise
 * shrinks such a menu to one side of the anchor and measures against the whole window, so on a TV the
 * list lost its last row and started inside the cropped overscan band. Call before `show()`, with the
 * width already set.
 */
internal fun ListPopupWindow.liftWhenCramped(anchor: View, rows: ListAdapter) {
    val widthSpec = View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY)
    val heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
    val parent = FrameLayout(anchor.context)
    val chrome = Rect().also { background?.getPadding(it) }
    val contentHeight = chrome.top + chrome.bottom + (0 until rows.count).sumOf { index ->
        rows.getView(index, null, parent).apply { measure(widthSpec, heightSpec) }.measuredHeight
    }
    val frame = Rect().also { anchor.getWindowVisibleDisplayFrame(it) }
    val overscan = anchor.context.tvOverscanInsets()
    val anchorTop = IntArray(2).also { anchor.getLocationOnScreen(it) }[1]
    val lift = popupLiftOffset(
        anchorTop = anchorTop,
        anchorBottom = anchorTop + anchor.height,
        contentHeight = contentHeight,
        safeTop = frame.top + overscan.top,
        safeBottom = frame.bottom - overscan.bottom,
    )
    if (lift != 0) {
        verticalOffset = lift
    }
}

/** The offset from the tile's bottom that keeps the menu inside the safe area, 0 where one side holds it. */
internal fun popupLiftOffset(
    anchorTop: Int,
    anchorBottom: Int,
    contentHeight: Int,
    safeTop: Int,
    safeBottom: Int,
): Int {
    val fitsOneSide = contentHeight <= maxOf(safeBottom - anchorBottom, anchorTop - safeTop)
    return if (fitsOneSide) 0 else maxOf(safeTop, safeBottom - contentHeight) - anchorBottom
}
