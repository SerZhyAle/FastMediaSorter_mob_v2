package com.sza.fastmediasorter.core.playback

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RadioTrackInfoWatchTest {

    private val changes = mutableListOf<Boolean>()

    private fun TestScope.watch() = RadioTrackInfoWatch(this) { changes.add(it) }

    private fun TestScope.passGrace() {
        advanceTimeBy(RadioTrackInfoWatch.GRACE_MS)
        runCurrent()
    }

    @Test
    fun risesAfterGraceOfAudioWithoutTrack() = runTest {
        val watch = watch()

        watch.onAudioFlowing()
        passGrace()

        assertTrue(watch.isUnavailable)
        assertEquals(listOf(true), changes)
    }

    @Test
    fun staysDownWhenTrackArrivesInTime() = runTest {
        val watch = watch()

        watch.onAudioFlowing()
        watch.onTrack(true)
        passGrace()

        assertFalse(watch.isUnavailable)
        assertTrue(changes.isEmpty())
    }

    @Test
    fun fallsWhenTrackArrivesLate() = runTest {
        val watch = watch()

        watch.onAudioFlowing()
        passGrace()
        watch.onTrack(true)

        assertFalse(watch.isUnavailable)
        assertEquals(listOf(true, false), changes)
    }

    @Test
    fun staysDownWithoutAudio() = runTest {
        val watch = watch()

        watch.onTrack(false)
        passGrace()

        assertFalse(watch.isUnavailable)
    }

    @Test
    fun resetForgetsTheSession() = runTest {
        val watch = watch()

        watch.onAudioFlowing()
        watch.reset()
        passGrace()

        assertFalse(watch.isUnavailable)
        assertTrue(changes.isEmpty())
    }

    @Test
    fun risesAgainWhenTrackIsWithdrawn() = runTest {
        val watch = watch()

        watch.onAudioFlowing()
        watch.onTrack(true)
        watch.onTrack(false)
        passGrace()

        assertTrue(watch.isUnavailable)
    }
}
