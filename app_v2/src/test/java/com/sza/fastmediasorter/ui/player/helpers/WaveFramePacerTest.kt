package com.sza.fastmediasorter.ui.player.helpers

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WaveFramePacerTest {

    private val pacer = WaveFramePacer()
    private var now = START_MS

    @Test
    fun `a pipeline that keeps up draws on every update`() {
        repeat(UPDATES) { assertTrue("update $it", updateAfter(FAST_MS)) }
    }

    @Test
    fun `one slow frame does not hold the backdrop`() {
        assertTrue(updateAfter(FAST_MS))
        assertTrue(updateAfter(SLOW_MS))
        assertTrue(updateAfter(FAST_MS))
    }

    @Test
    fun `consecutive slow frames hold the next one for a multiple of their cost`() {
        driveIntoHold()

        // 400 and 600 ms after the last drawn frame are inside the 800 ms hold; 800 ms ends it.
        assertFalse(updateAfter(SLOW_MS))
        assertFalse(updateAfter(SLOW_MS))
        assertTrue(updateAfter(SLOW_MS))
    }

    @Test
    fun `a fast frame after a hold returns the full rate`() {
        driveIntoHold()
        assertTrue(updateAfter(HOLD_MS - SLOW_MS))

        assertTrue(updateAfter(FAST_MS))
        assertTrue(updateAfter(FAST_MS))
    }

    @Test
    fun `a single slow frame after the probe holds again`() {
        driveIntoHold()
        assertTrue(updateAfter(HOLD_MS - SLOW_MS))
        assertTrue(updateAfter(FAST_MS))

        assertFalse(updateAfter(SLOW_MS))
    }

    @Test
    fun `the hold never exceeds one second`() {
        repeat(SLOW_FRAMES_DRAWN) { assertTrue(updateAfter(STALL_MS)) }

        assertFalse(updateAfter(STALL_MS))
        assertTrue(updateAfter(MAX_HOLD_MS - STALL_MS))
    }

    @Test
    fun `reset drops the hold`() {
        driveIntoHold()

        pacer.reset()

        assertTrue(updateAfter(FAST_MS))
    }

    /** Draws and measures three slow frames, leaving the pacer holding [SLOW_MS] after the last one. */
    private fun driveIntoHold() {
        repeat(SLOW_FRAMES_DRAWN) { assertTrue("slow frame $it", updateAfter(SLOW_MS)) }
        assertFalse(updateAfter(SLOW_MS))
    }

    private fun updateAfter(millis: Long): Boolean {
        now += millis
        return pacer.shouldDraw(now * NANOS_PER_MS)
    }

    private companion object {
        const val START_MS = 1_000L
        const val NANOS_PER_MS = 1_000_000L
        const val UPDATES = 120
        const val FAST_MS = 16L
        const val SLOW_MS = 200L
        const val STALL_MS = 400L

        /** Four times [SLOW_MS]. */
        const val HOLD_MS = 800L
        const val MAX_HOLD_MS = 1_000L
        const val SLOW_FRAMES_DRAWN = 3
    }
}
