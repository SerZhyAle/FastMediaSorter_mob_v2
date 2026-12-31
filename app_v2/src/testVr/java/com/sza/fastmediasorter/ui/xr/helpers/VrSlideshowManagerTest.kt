package com.sza.fastmediasorter.ui.xr.helpers

import android.os.Handler
import com.sza.fastmediasorter.core.xr.VrMediaType
import com.sza.fastmediasorter.core.xr.VrSlideshowSettings
import com.sza.fastmediasorter.ui.player.helpers.BackgroundMusicManager
import dagger.Lazy
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VrSlideshowManagerTest {

    private val handler = mockk<Handler>(relaxed = true)
    private val music = mockk<BackgroundMusicManager>(relaxed = true)
    private val show = VrSlideshowManager(Lazy { music }, handler, onTimer = {})

    @Test
    fun `the interval of a photo counts from the moment it is shown`() {
        show.open(SHOW)
        verify(exactly = 0) { handler.postDelayed(any(), any()) }

        show.onItemShown(VrMediaType.IMAGE)

        verify(exactly = 1) { handler.postDelayed(any(), INTERVAL_MS) }
    }

    @Test
    fun `a video that is played to its end has no interval`() {
        show.open(SHOW.copy(playVideosToEnd = true, skipVideos = false))

        show.onItemShown(VrMediaType.VIDEO)

        verify(exactly = 0) { handler.postDelayed(any(), any()) }
    }

    @Test
    fun `the running music is claimed at once and left alone until the first photo is up`() {
        show.open(SHOW)
        verify(exactly = 1) { music.initialize() }
        verify(exactly = 0) { music.update(any()) }

        show.onItemShown(VrMediaType.IMAGE)

        verify { music.update(match { it.slideshowActive && !it.paused && it.resourceId == MUSIC }) }
    }

    @Test
    fun `a pause in the headset mutes the music and is told to the flat player`() {
        show.open(SHOW)
        show.onItemShown(VrMediaType.IMAGE)
        assertNull(show.runningChange)

        show.toggle()

        assertFalse(show.isRunning)
        assertTrue(show.isActive)
        assertEquals(false, show.runningChange)
        verify { music.update(match { it.slideshowActive && it.paused }) }
    }

    @Test
    fun `without an interval the button starts nothing`() {
        show.open(VrSlideshowSettings(intervalMs = null))

        show.toggle()

        assertFalse(show.isActive)
        assertNull(show.runningChange)
    }

    @Test
    fun `only claimed music is given back`() {
        show.open(SHOW.copy(musicResourceId = null))
        show.release()
        verify(exactly = 0) { music.release() }

        show.open(SHOW)
        show.release()
        verify(exactly = 1) { music.release() }
    }

    private companion object {
        const val INTERVAL_MS = 5_000L
        const val MUSIC = 7L
        val SHOW = VrSlideshowSettings(running = true, intervalMs = INTERVAL_MS, musicResourceId = MUSIC)
    }
}
