package com.sza.fastmediasorter.ui.xr.helpers

import androidx.media3.common.C
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VrReachedPlaybackKeeperTest {

    private val film = mockk<Player> {
        every { currentPosition } returns 90_000L
        every { duration } returns 600_000L
        every { isCurrentMediaItemLive } returns false
        every { playWhenReady } returns true
        every { playbackParameters } returns PlaybackParameters(1.5f)
        every { volume } returns 0.4f
    }

    private var player: Player? = film
    private var heldByFocusLoss = false
    private var path: String? = FILM
    private var slideshowChange: Boolean? = null
    private val saved = mutableListOf<Triple<String, Long, Long>>()

    private val keeper = VrReachedPlaybackKeeper(
        playerProvider = { player },
        pausedByFocusLoss = { heldByFocusLoss },
        filePathProvider = { path },
        savePosition = { savedPath, positionMs, durationMs -> saved += Triple(savedPath, positionMs, durationMs) },
        slideshowRunning = { slideshowChange },
    )

    @Test
    fun `the reading outlives the player and is stored at once`() {
        keeper.remember()
        player = null

        val reached = keeper.reached()

        assertEquals(FILM, reached.sourcePath)
        assertEquals(90_000L, reached.video?.positionMs)
        assertEquals(1.5f, reached.video?.speed ?: 0f, 0f)
        assertEquals(0.4f, reached.video?.volume ?: 0f, 0f)
        assertEquals(listOf(Triple(FILM, 90_000L, 600_000L)), saved)
    }

    @Test
    fun `a film the host is holding counts as playing and a paused one does not`() {
        every { film.playWhenReady } returns false
        assertFalse(keeper.reached().video?.isPlaying ?: true)

        heldByFocusLoss = true
        assertTrue(keeper.reached().video?.isPlaying ?: false)
    }

    @Test
    fun `the slideshow is told of only after it was touched in the headset`() {
        assertNull(keeper.reached().slideshowRunning)

        slideshowChange = false
        assertEquals(false, keeper.reached().slideshowRunning)
    }

    @Test
    fun `a live source has no position to store`() {
        every { film.isCurrentMediaItemLive } returns true

        assertEquals(C.TIME_UNSET, keeper.reached().video?.positionMs)
        assertTrue(saved.isEmpty())
    }

    @Test
    fun `a film that is not prepared yet does not overwrite its stored position`() {
        every { film.currentPosition } returns 0L
        every { film.duration } returns C.TIME_UNSET

        assertEquals(C.TIME_UNSET, keeper.reached().video?.positionMs)
        assertTrue(saved.isEmpty())
    }

    @Test
    fun `the next item does not inherit the reading`() {
        keeper.remember()
        player = null
        keeper.forget()

        assertNull(keeper.reached().video)
    }

    @Test
    fun `nothing is stored when no flat player waits`() {
        path = null

        assertNull(keeper.reached().sourcePath)
        assertTrue(saved.isEmpty())
    }

    private companion object {
        const val FILM = "/storage/emulated/0/Movies/film.mp4"
    }
}
