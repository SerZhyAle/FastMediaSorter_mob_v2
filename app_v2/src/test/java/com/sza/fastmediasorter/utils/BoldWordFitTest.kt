package com.sza.fastmediasorter.utils

import android.text.Layout
import android.view.View
import android.widget.TextView
import androidx.core.text.bold
import androidx.core.text.buildSpannedString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * A bold title is drawn wider than the plain paint of its view, so a fit measured without the span let the
 * longest word of an app category break in the middle.
 *
 * Native graphics, because the legacy shadow measures text without looking at its size.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BoldWordFitTest {

    private val title = TextView(RuntimeEnvironment.getApplication()).apply {
        text = buildSpannedString {
            bold { append("Работа и $WORD") }
            append(" (4)")
        }
    }
    private val word = buildSpannedString { bold { append(WORD) } }
    private val startSize = title.textSize

    @Test
    fun `the longest bold word is shrunk until it fits its line`() {
        val room = (Layout.getDesiredWidth(word, title.paint) * NARROW_SHARE).toInt()

        fitInto(room)

        val drawn = Layout.getDesiredWidth(word, title.paint)
        assertTrue("the bold word ${drawn}px must fit ${room}px", drawn <= room)
        assertTrue("the title must not collapse to the floor", title.textSize > startSize * FLOOR_SHARE)
    }

    @Test
    fun `a title whose words fit keeps its size`() {
        fitInto((Layout.getDesiredWidth(word, title.paint) * WIDE_SHARE).toInt())

        assertEquals(startSize, title.textSize, 0f)
    }

    private fun fitInto(widthPx: Int) {
        title.keepLongestWordOnOneLine(startSize * FLOOR_SHARE)
        title.measure(
            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        title.layout(0, 0, title.measuredWidth, title.measuredHeight)
        title.viewTreeObserver.dispatchOnPreDraw()
    }

    private companion object {
        const val WORD = "продуктивность"
        const val NARROW_SHARE = 0.97f
        const val WIDE_SHARE = 1.5f
        const val FLOOR_SHARE = 0.5f
    }
}
