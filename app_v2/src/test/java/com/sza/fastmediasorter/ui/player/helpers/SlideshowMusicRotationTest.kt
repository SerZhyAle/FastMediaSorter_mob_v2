package com.sza.fastmediasorter.ui.player.helpers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.random.Random

/** MEDIA-VIEWER rules 7.2-7.3: track order and per-run failure bookkeeping. */
class SlideshowMusicRotationTest {

    private fun rotation(vararg tracks: String) = SlideshowMusicRotation(tracks.toList(), { it }, Random(SEED))

    @Test
    fun `the next track never repeats the one just loaded`() {
        val rotation = rotation("a", "b", "c")
        var previous: String? = null
        repeat(DRAWS) {
            val track = requireNotNull(rotation.next())
            assertNotEquals(previous, track)
            rotation.onLoaded(track)
            previous = track
        }
    }

    @Test
    fun `a single track loops`() {
        val rotation = rotation("only")
        rotation.onLoaded("only")
        assertEquals("only", rotation.next())
    }

    @Test
    fun `the last playable track repeats instead of retrying the broken one`() {
        val rotation = rotation("good", "bad")
        rotation.markFailed("bad")
        rotation.onLoaded("good")
        repeat(DRAWS) { assertEquals("good", rotation.next()) }
    }

    @Test
    fun `a candidate that failed to load does not free the finished track for a repeat`() {
        val rotation = rotation("a", "b", "c")
        rotation.onLoaded("a")
        rotation.markFailed("b")
        repeat(DRAWS) { assertEquals("c", rotation.next()) }
    }

    @Test
    fun `nothing is left once every track failed`() {
        val rotation = rotation("a", "b")
        rotation.onLoaded("a")
        rotation.markLoadedFailed()
        rotation.markFailed("b")
        assertNull(rotation.next())
    }

    private companion object {
        const val SEED = 7
        const val DRAWS = 50
    }
}
