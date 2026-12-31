package com.sza.fastmediasorter.ui.player.views

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.core.view.isVisible
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.utils.applySystemBarInsetPadding

/**
 * Bottom control row of a document reader that never covers the page: while the row is visible,
 * the content views it controls get a bottom margin equal to the row height.
 *
 * The row owns this because many call sites in two hosts toggle its visibility, and every one of
 * them has to release the strip again - the PDF content views are shared with the photo viewer.
 */
class ReaderControlsBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : LinearLayout(context, attrs) {

    private val insetUpdate = Runnable { updateContentInset() }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // A side navigation bar or a cutout would cover the buttons at the row's ends.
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

    private fun updateContentInset() {
        val host = parent as? ViewGroup ?: return
        val inset = if (isVisible) height else 0
        contentIds().forEach { contentId ->
            val content = host.findViewById<View>(contentId) ?: return@forEach
            val params = content.layoutParams as? MarginLayoutParams ?: return@forEach
            if (params.bottomMargin != inset) {
                params.bottomMargin = inset
                content.layoutParams = params
            }
        }
    }

    private fun contentIds(): List<Int> = when (id) {
        R.id.pdfControlsLayout -> listOf(
            R.id.photoDualSurfaceContainer,
            R.id.pdfScrollRecyclerView,
            R.id.translationLensOverlay,
        )

        R.id.epubControlsLayout -> listOf(R.id.epubWebView)
        else -> emptyList()
    }
}
