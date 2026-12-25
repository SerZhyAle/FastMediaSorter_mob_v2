package com.sza.fastmediasorter.ui.player

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the hue and brightness sliders do to a pixel, computed the way `ColorMatrixColorFilter` applies it. */
class VideoColorProcessorTest {

    @Test
    fun `neutral adjustments leave the picture unpainted`() {
        assertNull(VideoColorProcessor().buildColorMatrix())
    }

    @Test
    fun `resetting both sliders returns to an unpainted picture`() {
        val processor = VideoColorProcessor(initialHueDegrees = 90f, initialBrightnessAdjustment = -0.5f)
        assertNotNull(processor.buildColorMatrix())

        processor.setHueAdjustmentDegrees(0f)
        processor.setBrightnessAdjustment(0f)

        assertNull(processor.buildColorMatrix())
    }

    @Test
    fun `half turn of hue changes a red pixel and keeps greys`() {
        val processor = VideoColorProcessor(initialHueDegrees = 180f)

        val red = processor.paint(RED)
        assertTrue("red must lose its lead: ${red.toList()}", red[0] < red[1] && red[0] < red[2])
        assertArrayEquals(WHITE, processor.paint(WHITE), TOLERANCE)
        assertArrayEquals(GREY, processor.paint(GREY), TOLERANCE)
        assertArrayEquals(BLACK, processor.paint(BLACK), TOLERANCE)
    }

    @Test
    fun `third of a turn sends red towards green`() {
        val red = VideoColorProcessor(initialHueDegrees = 120f).paint(RED)

        assertTrue("green must lead: ${red.toList()}", red[1] > red[0] && red[1] > red[2])
    }

    @Test
    fun `lowest brightness darkens the picture without erasing it`() {
        val processor = VideoColorProcessor(initialBrightnessAdjustment = -1f)

        val white = processor.paint(WHITE)[0]
        assertEquals(CHANNEL_MAX / 4, white, TOLERANCE)
        assertTrue(processor.paint(GREY)[0] < white)
        assertArrayEquals(BLACK, processor.paint(BLACK), TOLERANCE)
    }

    @Test
    fun `highest brightness lifts the picture without erasing it`() {
        val processor = VideoColorProcessor(initialBrightnessAdjustment = 1f)

        val black = processor.paint(BLACK)[0]
        assertEquals(CHANNEL_MAX / 2, black, TOLERANCE)
        assertTrue(processor.paint(DARK_GREY)[0] > black)
        assertArrayEquals(WHITE, processor.paint(WHITE), TOLERANCE)
    }

    @Test
    fun `alpha is never changed`() {
        val matrix = VideoColorProcessor(45f, -1f).buildColorMatrix()

        assertArrayEquals(floatArrayOf(0f, 0f, 0f, 1f, 0f), matrix?.copyOfRange(15, 20), TOLERANCE)
    }

    private fun VideoColorProcessor.paint(pixel: FloatArray): FloatArray {
        val matrix = requireNotNull(buildColorMatrix())
        return FloatArray(3) { row ->
            val start = row * 5
            val value = pixel.indices.fold(matrix[start + 4]) { sum, i -> sum + matrix[start + i] * pixel[i] }
            value.coerceIn(0f, CHANNEL_MAX)
        }
    }

    private companion object {
        const val CHANNEL_MAX = 255f
        const val TOLERANCE = 0.5f
        val RED = floatArrayOf(255f, 0f, 0f)
        val WHITE = floatArrayOf(255f, 255f, 255f)
        val GREY = floatArrayOf(128f, 128f, 128f)
        val DARK_GREY = floatArrayOf(40f, 40f, 40f)
        val BLACK = floatArrayOf(0f, 0f, 0f)
    }
}
