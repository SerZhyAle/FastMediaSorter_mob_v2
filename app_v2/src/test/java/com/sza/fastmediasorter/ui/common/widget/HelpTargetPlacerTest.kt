package com.sza.fastmediasorter.ui.common.widget

import android.content.Context
import android.graphics.Matrix
import android.view.ContextThemeWrapper
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageButton
import com.sza.fastmediasorter.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HelpTargetPlacerTest {

    private lateinit var context: Context
    private var target = 0
    private var glyph = 0

    @Before
    fun setUp() {
        context = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.Theme_FastMediaSorter_App)
        target = context.resources.getDimensionPixelSize(R.dimen.touch_target_min_height)
        glyph = context.resources.getDimensionPixelSize(R.dimen.settings_help_icon_size)
    }

    @Test
    fun `target is the full size around the slot and inside the row`() {
        val fixture = Fixture(rowHeight = target + glyph * 2, slotLeft = target * 2, slotTop = glyph)
        fixture.placer.place()

        assertEquals(target, fixture.button.width)
        assertEquals(target, fixture.button.height)
        assertTrue(fixture.button.left >= 0 && fixture.button.bottom <= fixture.row.height)
        assertGlyphOnSlot(fixture)
    }

    @Test
    fun `slot near the row top shifts the box down and keeps the glyph on the slot`() {
        val fixture = Fixture(rowHeight = target, slotLeft = target * 2, slotTop = 0)
        fixture.placer.place()

        assertEquals(0, fixture.button.top)
        assertEquals(target, fixture.button.height)
        assertGlyphOnSlot(fixture)
    }

    @Test
    fun `box end never passes a control after the slot`() {
        val fixture = Fixture(rowHeight = target, slotLeft = target * 2, slotTop = (target - glyph) / 2)
        val fence = fixture.addFence(left = target * 2 + glyph + 2, top = 0, width = target, height = target)
        fixture.layout()
        fixture.placer.place()

        assertTrue(fixture.button.right <= fence.left)
        assertEquals(target, fixture.button.width)
    }

    @Test
    fun `box bottom never passes a control below the slot`() {
        val fixture = Fixture(rowHeight = target * 3, slotLeft = target * 2, slotTop = (target - glyph) / 2)
        val fence = fixture.addFence(left = 0, top = target, width = target * 6, height = target)
        fixture.layout()
        fixture.placer.place()

        assertTrue(fixture.button.bottom <= fence.top)
        assertEquals(target, fixture.button.height)
    }

    @Test
    fun `hidden help asks for no height floor`() {
        val fixture = Fixture(rowHeight = target, slotLeft = target, slotTop = 0)
        assertEquals(target, fixture.placer.heightFloor())

        fixture.button.visibility = View.GONE
        assertEquals(0, fixture.placer.heightFloor())
    }

    private fun assertGlyphOnSlot(fixture: Fixture) {
        val values = FloatArray(9)
        fixture.button.imageMatrix.getValues(values)
        assertEquals((fixture.slot.left - fixture.button.left).toFloat(), values[Matrix.MTRANS_X], 0.5f)
        assertEquals((fixture.slot.top - fixture.button.top).toFloat(), values[Matrix.MTRANS_Y], 0.5f)
    }

    private inner class Fixture(rowHeight: Int, slotLeft: Int, slotTop: Int) {
        val row = FrameLayout(context)
        val slot = View(context)
        val button = ImageButton(context)
        private val fenceViews = mutableListOf<View>()
        val placer = HelpTargetPlacer(row, button, slot) { fenceViews }
        private val rowWidth = target * 6
        private val rowHeightPx = rowHeight

        init {
            val slotParams = FrameLayout.LayoutParams(glyph, glyph)
            slotParams.leftMargin = slotLeft
            slotParams.topMargin = slotTop
            row.addView(slot, slotParams)
            button.setImageResource(R.drawable.ic_help_outline)
            row.addView(button, FrameLayout.LayoutParams(0, 0))
            layout()
        }

        fun addFence(left: Int, top: Int, width: Int, height: Int): View {
            val fence = View(context)
            val fenceParams = FrameLayout.LayoutParams(width, height)
            fenceParams.leftMargin = left
            fenceParams.topMargin = top
            row.addView(fence, fenceParams)
            fenceViews += fence
            return fence
        }

        fun layout() {
            row.measure(
                View.MeasureSpec.makeMeasureSpec(rowWidth, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(rowHeightPx, View.MeasureSpec.EXACTLY),
            )
            row.layout(0, 0, rowWidth, rowHeightPx)
        }
    }
}
