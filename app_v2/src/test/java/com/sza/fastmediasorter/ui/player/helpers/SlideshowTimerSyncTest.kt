package com.sza.fastmediasorter.ui.player.helpers

import org.junit.Assert.assertEquals
import org.junit.Test

class SlideshowTimerSyncTest {

    @Test
    fun `a paused show holds its timer instead of ending`() {
        assertEquals(SlideshowTimerSync.HOLD, slideshowTimerSyncFor(isShowActive = true, isPaused = true))
    }

    @Test
    fun `a running show keeps the timer running`() {
        assertEquals(SlideshowTimerSync.RUN, slideshowTimerSyncFor(isShowActive = true, isPaused = false))
    }

    @Test
    fun `an ended show stops the timer even with a pause left behind`() {
        assertEquals(SlideshowTimerSync.STOP, slideshowTimerSyncFor(isShowActive = false, isPaused = true))
    }
}
