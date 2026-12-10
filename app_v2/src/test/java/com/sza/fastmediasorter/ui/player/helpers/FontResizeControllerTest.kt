package com.sza.fastmediasorter.ui.player.helpers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.roundToInt

class FontResizeControllerTest {

    @Test
    fun increaseStep_from18Px_gives20Px() {
        assertEquals(20, FontResizeController.increaseStep(18f, EPUB_MIN, EPUB_MAX).roundToInt())
    }

    @Test
    fun decreaseStep_from20Px_gives18Px() {
        assertEquals(18, FontResizeController.decreaseStep(20f, EPUB_MIN, EPUB_MAX).roundToInt())
    }

    @Test
    fun stepsClampAtBothEnds() {
        assertEquals(EPUB_MAX, FontResizeController.increaseStep(EPUB_MAX, EPUB_MIN, EPUB_MAX), 0f)
        assertEquals(EPUB_MIN, FontResizeController.decreaseStep(EPUB_MIN, EPUB_MIN, EPUB_MAX), 0f)
    }

    @Test
    fun everyWholePixelSizeMovesByAtLeastOnePixelPerPress() {
        for (size in EPUB_MIN.toInt() until EPUB_MAX.toInt()) {
            val up = FontResizeController.increaseStep(size.toFloat(), EPUB_MIN, EPUB_MAX).roundToInt()
            assertTrue("increase from $size gave $up", up >= size + 1)
        }
        for (size in EPUB_MIN.toInt() + 1..EPUB_MAX.toInt()) {
            val down = FontResizeController.decreaseStep(size.toFloat(), EPUB_MIN, EPUB_MAX).roundToInt()
            assertTrue("decrease from $size gave $down", down <= size - 1)
        }
    }

    @Test
    fun buttonStepIsFinerThanTheSwipeStep() {
        val swipe = FontResizeController.increase(18f, EPUB_MIN, EPUB_MAX)
        val button = FontResizeController.increaseStep(18f, EPUB_MIN, EPUB_MAX)
        assertTrue("button $button should stay below swipe $swipe", button < swipe)
    }

    @Test
    fun swipeStepStaysProportionalToTheRange() {
        assertEquals(18f + (EPUB_MAX - EPUB_MIN) / 7f, FontResizeController.increase(18f, EPUB_MIN, EPUB_MAX), 0.001f)
    }

    private companion object {
        const val EPUB_MIN = 6f
        const val EPUB_MAX = 144f
    }
}
