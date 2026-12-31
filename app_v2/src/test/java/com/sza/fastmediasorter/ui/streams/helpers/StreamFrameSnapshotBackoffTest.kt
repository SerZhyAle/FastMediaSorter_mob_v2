package com.sza.fastmediasorter.ui.streams.helpers

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * S1169: [backoffDelayMs] is the pure exponential-backoff schedule for repeated stream-capture
 * failures. The capture path itself is device-only (ExoPlayer), so only the delay math is unit-tested.
 * FMSAND-5846 (STRMOB-0495): also covers [unpaddedFrameWidth] padding-column detection.
 */
class StreamFrameSnapshotBackoffTest {

    private val paddingGreen = 0xFF008700.toInt()
    private val pictureGray = 0xFF303030.toInt()

    @Test
    fun `no failures means no delay - a success resets the counter to zero`() {
        assertEquals(0L, backoffDelayMs(0))
        assertEquals(0L, backoffDelayMs(-1))
    }

    @Test
    fun `delay doubles per consecutive failure`() {
        assertEquals(60_000L, backoffDelayMs(1))
        assertEquals(120_000L, backoffDelayMs(2))
        assertEquals(240_000L, backoffDelayMs(3))
    }

    @Test
    fun `delay clamps at the five-minute cap`() {
        // failure 4 would be 480s uncapped; every failure from here stays at the 300s ceiling.
        assertEquals(300_000L, backoffDelayMs(4))
        assertEquals(300_000L, backoffDelayMs(5))
        assertEquals(300_000L, backoffDelayMs(50))
    }

    @Test
    fun `a green run on the right edge is cut together with its seam column`() {
        assertEquals(599, unpaddedFrameWidth(640, 360) { x, _ -> if (x >= 600) paddingGreen else pictureGray })
    }

    @Test
    fun `a frame without padding keeps its width`() {
        assertEquals(640, unpaddedFrameWidth(640, 360) { _, _ -> pictureGray })
    }

    @Test
    fun `a column that is green only in places is picture`() {
        assertEquals(640, unpaddedFrameWidth(640, 360) { _, y -> if (y < 100) paddingGreen else pictureGray })
    }

    @Test
    fun `a green area wider than any padding is left alone`() {
        assertEquals(640, unpaddedFrameWidth(640, 360) { x, _ -> if (x >= 320) paddingGreen else pictureGray })
    }

    @Test
    fun `the wide run a narrow stream leaves in its stride is cut`() {
        assertEquals(529, unpaddedFrameWidth(640, 360) { x, _ -> if (x >= 530) paddingGreen else pictureGray })
    }

    @Test
    fun `a green run at the max padding limit is still cut with its seam column`() {
        assertEquals(479, unpaddedFrameWidth(640, 360) { x, _ -> if (x >= 480) paddingGreen else pictureGray })
        assertEquals(640, unpaddedFrameWidth(640, 360) { x, _ -> if (x >= 479) paddingGreen else pictureGray })
    }

    @Test
    fun `non-positive frame dimensions are returned unchanged`() {
        assertEquals(0, unpaddedFrameWidth(0, 360) { _, _ -> paddingGreen })
        assertEquals(640, unpaddedFrameWidth(640, 0) { _, _ -> paddingGreen })
    }
}
