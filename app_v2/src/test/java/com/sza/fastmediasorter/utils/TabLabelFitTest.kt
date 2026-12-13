package com.sza.fastmediasorter.utils

import android.text.Layout
import android.text.Spanned
import android.text.style.AbsoluteSizeSpan
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.view.ContextThemeWrapper
import androidx.core.view.children
import com.google.android.material.tabs.TabLayout
import com.sza.fastmediasorter.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * A tab label too wide for its tab must be fitted once and then leave the window alone. Fitting it through the
 * label's own text size made Material restore the size on every measure, so the main screen redrew without end
 * on a Russian UI.
 *
 * Native graphics, because the legacy shadow measures text without looking at its size.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TabLabelFitTest {

    private val tabLayout = TabLayout(
        ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.Theme_FastMediaSorter),
    ).apply {
        tabMode = TabLayout.MODE_SCROLLABLE
        addTab(newTab().setText(LABEL).setIcon(R.drawable.ic_resource_local))
    }
    private val tabView = (tabLayout.getChildAt(0) as ViewGroup).getChildAt(0) as ViewGroup
    private val label = tabView.children.filterIsInstance<TextView>().first()
    private val tabTextSize = label.textSize

    @Test
    fun `a label wider than its tab is fitted and the layout settles`() {
        pinTabToLabelShare(NARROW_SHARE)
        label.keepTabLabelOnOneLine(tabTextSize * FLOOR_SHARE)

        repeat(SETTLE_FRAMES) { drawFrame() }

        assertFalse("the tab strip must stop asking for a layout", tabLayout.isLayoutRequested)
        assertEquals("the label's own size belongs to the tab", tabTextSize, label.textSize, 0f)
        val room = tabView.width - tabView.paddingLeft - tabView.paddingRight
        val drawn = Layout.getDesiredWidth(label.text, label.paint)
        assertTrue("the fitted label ${drawn}px must fit ${room}px", drawn <= room)
        assertTrue("the label must not collapse to the floor", fittedSizes().single() > tabTextSize * FLOOR_SHARE)
    }

    @Test
    fun `a label that fits its tab is left as it is`() {
        pinTabToLabelShare(WIDE_SHARE)
        label.keepTabLabelOnOneLine(tabTextSize * FLOOR_SHARE)

        repeat(SETTLE_FRAMES) { drawFrame() }

        assertFalse(tabLayout.isLayoutRequested)
        assertTrue(fittedSizes().isEmpty())
    }

    private fun pinTabToLabelShare(share: Float) {
        val pinned = (label.paint.measureText(LABEL) * share).toInt() + tabView.paddingLeft + tabView.paddingRight
        tabView.layoutParams = tabView.layoutParams.apply { width = pinned }
        tabView.minimumWidth = pinned
    }

    private fun drawFrame() {
        tabLayout.measure(
            View.MeasureSpec.makeMeasureSpec(SCREEN_PX, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(SCREEN_PX, View.MeasureSpec.AT_MOST),
        )
        tabLayout.layout(0, 0, tabLayout.measuredWidth, tabLayout.measuredHeight)
        label.viewTreeObserver.dispatchOnPreDraw()
    }

    private fun fittedSizes(): List<Int> {
        val text = label.text as? Spanned ?: return emptyList()
        return text.getSpans(0, text.length, AbsoluteSizeSpan::class.java).map { it.size }
    }

    private companion object {
        const val LABEL = "Локальные"
        const val SCREEN_PX = 1080
        const val SETTLE_FRAMES = 5
        const val NARROW_SHARE = 0.8f
        const val WIDE_SHARE = 1.5f
        const val FLOOR_SHARE = 0.5f
    }
}
