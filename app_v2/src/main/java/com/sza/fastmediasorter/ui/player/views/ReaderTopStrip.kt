package com.sza.fastmediasorter.ui.player.views

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.core.view.children
import androidx.core.view.descendants
import androidx.core.view.isVisible
import com.sza.fastmediasorter.R

/**
 * Top control strip of a reader (search, read aloud) that never covers the book text: visible
 * sibling strips stack in layout order and the EPUB content starts below the last of them.
 *
 * The strip owns this because several managers in two hosts toggle its visibility.
 */
class ReaderTopStrip @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : LinearLayout(context, attrs) {

    private val insetUpdate = Runnable { updateStack() }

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
        val content = host.descendants.firstOrNull { it.id == R.id.epubWebView } ?: return
        setTopMargin(content, contentInset(host, content, stackHeight))
    }

    // The landscape host keeps the strips outside the media container, which may start lower than
    // they do, so the inset is the real overlap and not the stack height.
    private fun contentInset(host: ViewGroup, content: View, stackHeight: Int): Int {
        val contentHost = content.parent as? View
        if (stackHeight == 0 || contentHost == null) return 0
        val stackBottom = windowTop(host) + host.paddingTop + stackHeight
        return (stackBottom - windowTop(contentHost) - contentHost.paddingTop).coerceAtLeast(0)
    }

    private fun windowTop(view: View): Int = IntArray(2).also(view::getLocationInWindow)[1]

    private fun setTopMargin(view: View, margin: Int) {
        val params = view.layoutParams as? MarginLayoutParams ?: return
        if (params.topMargin != margin) {
            params.topMargin = margin
            view.layoutParams = params
        }
    }
}
