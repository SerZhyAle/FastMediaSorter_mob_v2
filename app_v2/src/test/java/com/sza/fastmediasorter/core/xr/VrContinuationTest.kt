package com.sza.fastmediasorter.core.xr

import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.PlaybackOrderMode
import com.sza.fastmediasorter.domain.model.ResourceProfile
import com.sza.fastmediasorter.ui.player.PlayerViewModel
import com.sza.fastmediasorter.ui.player.helpers.toVrContinuation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VrContinuationTest {

    @Test
    fun `a photo stays for the interval and a video leaves at its own end`() {
        val show = VrSlideshowSettings(intervalMs = INTERVAL_MS)

        assertEquals(INTERVAL_MS, show.timerFor(VrMediaType.IMAGE))
        assertEquals(INTERVAL_MS, show.timerFor(VrMediaType.GIF))
        assertNull(show.timerFor(VrMediaType.VIDEO))
    }

    @Test
    fun `a video leaves on the timer when it is not played to its end`() {
        val cut = VrSlideshowSettings(intervalMs = INTERVAL_MS, playVideosToEnd = false)
        val skipped = VrSlideshowSettings(intervalMs = INTERVAL_MS, skipVideos = true)

        assertEquals(INTERVAL_MS, cut.timerFor(VrMediaType.VIDEO))
        assertEquals(INTERVAL_MS, skipped.timerFor(VrMediaType.VIDEO))
    }

    @Test
    fun `a media library never changes files on a timer`() {
        assertNull(VrContinuation.slideshowIntervalMs(seconds = 5, profile = ResourceProfile.VIDEO_LIBRARY))
        assertNull(VrContinuation.slideshowIntervalMs(seconds = 5, profile = ResourceProfile.AUDIO_LIBRARY))
        assertEquals(5_000L, VrContinuation.slideshowIntervalMs(seconds = 5, profile = ResourceProfile.NONE))
        assertEquals(1_000L, VrContinuation.slideshowIntervalMs(seconds = 0, profile = null))
    }

    @Test
    fun `a stored continuation waits for the viewer and keeps music only when it is enabled`() {
        val settings = AppSettings(slideshowInterval = 7, slideshowMusicResourceId = MUSIC_ID)

        val silent = VrContinuation.stored(PlaybackOrderMode.SHUFFLE, resource = null, settings = settings)
        val sounding = VrContinuation.stored(
            PlaybackOrderMode.SHUFFLE,
            resource = null,
            settings = settings.copy(enableSlideshowBackgroundMusic = true),
        )

        assertEquals(PlaybackOrderMode.SHUFFLE, silent.playbackOrder)
        assertFalse(silent.slideshow.running)
        assertEquals(7_000L, silent.slideshow.intervalMs)
        assertNull(silent.slideshow.musicResourceId)
        assertEquals(MUSIC_ID, sounding.slideshow.musicResourceId)
    }

    @Test
    fun `a running slideshow hands over its interval and its music`() {
        val state = PlayerViewModel.PlayerState(
            isSlideShowActive = true,
            isPaused = false,
            slideShowInterval = INTERVAL_MS,
            slideshowMusicResourceId = MUSIC_ID,
            enableSlideshowBackgroundMusic = true,
            playbackOrderMode = PlaybackOrderMode.PLAY_THROUGH,
        )

        val continuation = state.toVrContinuation()

        assertEquals(PlaybackOrderMode.PLAY_THROUGH, continuation.playbackOrder)
        assertTrue(continuation.slideshow.running)
        assertEquals(INTERVAL_MS, continuation.slideshow.intervalMs)
        assertEquals(MUSIC_ID, continuation.slideshow.musicResourceId)
        assertFalse(state.copy(isPaused = true).toVrContinuation().slideshow.running)
    }

    private companion object {
        const val INTERVAL_MS = 4_000L
        const val MUSIC_ID = 9L
    }
}
