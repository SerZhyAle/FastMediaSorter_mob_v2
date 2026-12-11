package com.sza.fastmediasorter.ui.common.widget

import android.graphics.Matrix
import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import com.sza.fastmediasorter.R

/**
 * Lays a settings row's help button out as a 48 by 48 dp target around the glyph-sized [slot] its
 * caption line keeps (S5185, `UI-SIZING` rule 4).
 *
 * The button is a direct child of [row], not of the caption line: a touch reaches a child only inside
 * the bounds of every ancestor, and the caption line is as tall as the 24 dp glyph. The target is the
 * button's real bounds rather than a `TouchDelegate`, because a delegate's area is invisible to focus
 * and accessibility and here would extend over the row's own target (`UI-SIZING` rule 5).
 *
 * The row declares the button `0dp` square so the linear flow never reserves room for it, then calls
 * [place] at the end of `onLayout`. The box is centred on the slot, kept off every visible [fences]
 * control and shifted (never shrunk) into the row; the glyph is drawn back onto the slot through the
 * image matrix. Nothing here requests another layout pass, which inside `onLayout` would loop.
 */
class HelpTargetPlacer(
    private val row: ViewGroup,
    private val button: ImageButton,
    private val slot: View,
    private val fences: () -> List<View> = { emptyList() },
) {

    private val targetPx = row.resources.getDimensionPixelSize(R.dimen.touch_target_min_height)
    private val slotRect = Rect()
    private val fenceRect = Rect()
    private val glyphMatrix = Matrix()
    private val flowSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.EXACTLY)

    init {
        row.clipToPadding = false
        button.scaleType = ImageView.ScaleType.MATRIX
    }

    /** Minimum row height the target needs: the target size while help shows, else 0. */
    fun heightFloor(): Int = if (button.visibility == View.VISIBLE) targetPx else 0

    /** Positions the button; the row calls it after `super.onLayout`. */
    fun place() {
        if (button.visibility != View.VISIBLE || slot.visibility != View.VISIBLE) return
        slotRect.set(0, 0, slot.width, slot.height)
        row.offsetDescendantRectToMyCoords(slot, slotRect)
        var maxRight = row.width
        var maxBottom = row.height
        for (fence in fences()) {
            if (fence.visibility != View.VISIBLE || fence.width == 0) continue
            fenceRect.set(0, 0, fence.width, fence.height)
            row.offsetDescendantRectToMyCoords(fence, fenceRect)
            if (fenceRect.top >= slotRect.bottom) {
                maxBottom = minOf(maxBottom, fenceRect.top)
            } else if (fenceRect.left >= slotRect.right && fenceRect.bottom > slotRect.top) {
                maxRight = minOf(maxRight, fenceRect.left)
            }
        }
        val left = clampStart(slotRect.centerX() - targetPx / 2, maxRight)
        val top = clampStart(slotRect.centerY() - targetPx / 2, maxBottom)
        val exact = View.MeasureSpec.makeMeasureSpec(targetPx, View.MeasureSpec.EXACTLY)
        button.measure(exact, exact)
        button.layout(left, top, left + targetPx, top + targetPx)
        // A row re-laid out without a re-measure reads this measured width, not the 0dp flow width; in
        // RTL its start offset is (row width - measured total), so a stale target width shifted the
        // switch off the row's end by one target (S5408). The laid-out bounds keep the target size.
        button.measure(flowSpec, flowSpec)
        applyGlyphMatrix(slotRect.left - left, slotRect.top - top)
    }

    private fun clampStart(start: Int, maxEnd: Int): Int =
        start.coerceAtMost(maxEnd - targetPx).coerceAtLeast(0)

    private fun applyGlyphMatrix(dx: Int, dy: Int) {
        val drawable = button.drawable ?: return
        glyphMatrix.reset()
        if (drawable.intrinsicWidth > 0 && drawable.intrinsicHeight > 0) {
            glyphMatrix.setScale(
                slotRect.width().toFloat() / drawable.intrinsicWidth,
                slotRect.height().toFloat() / drawable.intrinsicHeight,
            )
        }
        glyphMatrix.postTranslate(dx.toFloat(), dy.toFloat())
        button.imageMatrix = glyphMatrix
    }
}
