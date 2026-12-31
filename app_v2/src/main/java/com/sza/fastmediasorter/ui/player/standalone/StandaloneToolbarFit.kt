package com.sza.fastmediasorter.ui.player.standalone

import android.view.ViewGroup
import android.widget.HorizontalScrollView
import androidx.core.view.children
import androidx.core.view.isVisible

/** Viewport width left over after whole buttons, only when the row scrolls; otherwise nothing. */
internal fun wholeButtonRemainder(viewport: Int, content: Int, button: Int): Int =
    if (button > 0 && content > viewport) viewport % button else 0

/** Narrows a scrolling row of equal buttons to whole ones, so none is cut in half at rest. */
fun HorizontalScrollView.showWholeButtonsOnly() {
    val row = getChildAt(0) as? ViewGroup ?: return
    val fit = Runnable {
        val buttons = row.children.filter { it.isVisible }.toList()
        val buttonWidth = buttons.firstOrNull()?.width ?: 0
        val remainder = wholeButtonRemainder(width, buttons.sumOf { it.width }, buttonWidth)
        if (paddingEnd != remainder) {
            setPaddingRelative(paddingStart, paddingTop, remainder, paddingBottom)
        }
    }
    // Both edges matter: rotation resizes the viewport, a button appearing later resizes the row.
    // Posted, because a padding change requested from inside a layout pass is dropped.
    addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> post(fit) }
    row.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> post(fit) }
}
