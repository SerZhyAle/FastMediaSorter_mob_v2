package com.sza.fastmediasorter.core.xr

import androidx.media3.common.C
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class VrReachedPlaybackTest {

    private val launched = VrPanelReturnTarget.Player(
        resourceId = 7L,
        windowId = "window",
        sourceFilePath = FILM,
        playlistIndex = 3,
        resumeIsPlaying = false,
        resumeSlideshowEnabled = false,
        detectedStereoModeName = "SBS_FULL",
        snapshot = PlayerStateSnapshot(
            fileUriString = FILM,
            videoPositionMs = 1_000L,
            photoZoom = 2.5f,
            photoPanX = 40f,
            photoPanY = 60f,
            commandPanelVisible = false,
            fullscreen = true,
        ),
        sourcePinProof = "proof",
    )

    private val reachedVideo = VrReachedVideo(
        positionMs = 90_000L,
        durationMs = 600_000L,
        speed = 1.5f,
        isPlaying = true,
        volume = 0.4f,
    )

    @Test
    fun `the launched film comes back at the reached position and play state`() {
        val target = launched.continuedAt(VrReachedPlayback(FILM, reachedVideo))

        assertEquals(FILM, target.sourceFilePath)
        assertTrue(target.resumeIsPlaying)
        assertEquals(90_000L, target.snapshot.videoPositionMs)
        assertEquals(1.5f, target.snapshot.videoPlaybackSpeed, 0f)
        assertTrue(target.snapshot.videoIsPlaying)
        assertEquals(0.4f, target.snapshot.videoVolume, 0f)
        assertEquals("SBS_FULL", target.detectedStereoModeName)
        assertEquals("proof", target.sourcePinProof)
        assertTrue(target.snapshot.fullscreen)
    }

    @Test
    fun `a neighbour comes back at its own position without the launched file's zoom and layout`() {
        val target = launched.continuedAt(VrReachedPlayback(NEIGHBOUR, reachedVideo))

        assertEquals(NEIGHBOUR, target.sourceFilePath)
        assertEquals(NEIGHBOUR, target.snapshot.fileUriString)
        assertEquals(90_000L, target.snapshot.videoPositionMs)
        assertNull(target.detectedStereoModeName)
        assertEquals(1f, target.snapshot.photoZoom, 0f)
        assertEquals(0f, target.snapshot.photoPanX, 0f)
        assertEquals(0f, target.snapshot.photoPanY, 0f)
    }

    @Test
    fun `a neighbour without a player does not inherit the launched position`() {
        val target = launched.continuedAt(VrReachedPlayback(NEIGHBOUR, video = null))

        assertEquals(NEIGHBOUR, target.sourceFilePath)
        assertEquals(C.TIME_UNSET, target.snapshot.videoPositionMs)
        assertFalse(target.resumeIsPlaying)
    }

    @Test
    fun `a slideshow changed in the headset comes back changed for a photo too`() {
        val running = launched.copy(resumeSlideshowEnabled = true)

        val untouched = running.continuedAt(VrReachedPlayback(NEIGHBOUR, video = null))
        val stopped = running.continuedAt(VrReachedPlayback(NEIGHBOUR, video = null, slideshowRunning = false))
        val started = launched.continuedAt(VrReachedPlayback(FILM, reachedVideo, slideshowRunning = true))

        assertTrue(untouched.resumeSlideshowEnabled)
        assertFalse(stopped.resumeSlideshowEnabled)
        assertTrue(started.resumeSlideshowEnabled)
        assertEquals(90_000L, started.snapshot.videoPositionMs)
    }

    @Test
    fun `without anything reached the target stays as launched`() {
        assertSame(launched, launched.continuedAt(null))
        assertSame(launched, launched.continuedAt(VrReachedPlayback(sourcePath = null, video = null)))
        assertSame(launched, launched.continuedAt(VrReachedPlayback(FILM, video = null)))
    }

    private companion object {
        const val FILM = "/storage/emulated/0/Movies/film.mp4"
        const val NEIGHBOUR = "/storage/emulated/0/Movies/next.mp4"
    }
}
