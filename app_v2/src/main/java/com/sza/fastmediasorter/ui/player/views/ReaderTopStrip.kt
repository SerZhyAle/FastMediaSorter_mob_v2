package com.sza.fastmediasorter.ui.player.views

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.core.view.children
import androidx.core.view.isVisible
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.utils.applySystemBarInsetPadding

/**
 * Top control strip of a reader (search, read aloud) that never covers the book text: visible
 * sibling strips stack in layout order and the EPUB content starts below the last of them. The strips
 * and the content share one parent in every host layout, so the stack height is the content inset.
 *
 * The strip owns this because several managers in two hosts toggle its visibility.
 */
class ReaderTopStrip @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : LinearLayout(context, attrs) {

    private val insetUpdate = Runnable { updateStack() }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // A side navigation bar or a cutout would cover the buttons at the row's end.
        applySystemBarInsetPadding(applyTop = false, applyBottom = false)
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        scheduleInsetUpdate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        scheduleInsetUpdate()
    }

    // Posted because a layout request made from inside a layout pass is not honoured.
    private fun scheduleInsetUpdate() {
        removeCallbacks(insetUpdate)
        post(insetUpdate)
    }

    private fun updateStack() {
        val host = parent as? ViewGroup ?: return
        var stackHeight = 0
        host.children.filterIsInstance<ReaderTopStrip>().forEach { strip ->
            setTopMargin(strip, stackHeight)
            if (strip.isVisible) stackHeight += strip.height
        }
        val content = host.children.firstOrNull { it.id == R.id.epubWebView } ?: return
        setTopMargin(content, stackHeight)
    }

    private fun setTopMargin(view: View, margin: Int) {
        val params = view.layoutParams as? MarginLayoutParams ?: return
        if (params.topMargin != margin) {
            params.topMargin = margin
            view.layoutParams = params
        }
    }
}
