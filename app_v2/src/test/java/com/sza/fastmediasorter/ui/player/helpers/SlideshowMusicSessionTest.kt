package com.sza.fastmediasorter.ui.player.helpers

import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** The F091 conformance cases of MEDIA-VIEWER section 2 over a fake player backend. */
class SlideshowMusicSessionTest {

    private class FakeBackend : SlideshowMusicBackend<String> {
        var source: List<MediaFile>? = emptyList()
        val unplayable = mutableSetOf<String>()
        var prepareGate: CompletableDeferred<Unit>? = null
        val loaded = mutableListOf<String>()
        var looping = false
        var soundOn = false
        var unloads = 0
        var shownName: String? = null
        val failures = mutableListOf<SlideshowMusicFailure>()

        override suspend fun scan(resourceId: Long): List<MediaFile>? = source

        override suspend fun prepare(track: MediaFile): String? {
            prepareGate?.await()
            return track.path.takeUnless { it in unplayable }
        }

        override fun load(prepared: String, loop: Boolean) {
            loaded.add(prepared)
            looping = loop
        }

        override fun setSounding(sounding: Boolean) {
            soundOn = sounding
        }

        override fun unload() {
            unloads++
            soundOn = false
        }

        override fun showTrack(name: String?) {
            shownName = name
        }

        override fun report(failure: SlideshowMusicFailure) {
            failures.add(failure)
        }
    }

    private val backend = FakeBackend()
    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private val session = SlideshowMusicSession(backend, scope, Random(SEED))

    // The session launches its loads here; joining after each test keeps a load left suspended
    // from outliving the test that started it.
    @After
    fun tearDown() {
        runBlocking { scope.coroutineContext.job.cancelAndJoin() }
    }

    private fun track(name: String) = MediaFile(
        name = "$name.mp3",
        path = "/music/$name.mp3",
        type = MediaType.AUDIO,
        size = 1L,
        createdDate = 0L,
    )

    private fun play() = session.update(SOURCE_ID, maySound = true)

    @Test
    fun `a running slideshow plays a track and names it`() {
        backend.source = listOf(track("a"), track("b"))
        play()
        assertTrue(backend.soundOn)
        assertEquals(backend.loaded.single().substringAfterLast('/').substringBeforeLast('.'), backend.shownName)
        assertFalse(backend.looping)
    }

    @Test
    fun `a finished track and a manual skip move to another track`() {
        backend.source = listOf(track("a"), track("b"), track("c"))
        play()
        session.onTrackEnded()
        session.skip()
        assertEquals(3, backend.loaded.size)
        assertNotEquals(backend.loaded[0], backend.loaded[1])
        assertNotEquals(backend.loaded[1], backend.loaded[2])
    }

    @Test
    fun `a single track source loops`() {
        backend.source = listOf(track("a"))
        play()
        assertTrue(backend.looping)
    }

    @Test
    fun `a track that cannot be fetched is skipped without a message`() {
        backend.source = listOf(track("a"), track("b"))
        backend.unplayable.add(track("a").path)
        play()
        assertEquals(listOf(track("b").path), backend.loaded)
        assertTrue(backend.failures.isEmpty())
    }

    @Test
    fun `every track failing to fetch stops the run with one message`() {
        backend.source = listOf(track("a"), track("b"))
        backend.unplayable.addAll(listOf(track("a").path, track("b").path))
        play()
        play()
        assertEquals(listOf(SlideshowMusicFailure.ALL_TRACKS_FAILED), backend.failures)
        assertNull(backend.shownName)
    }

    @Test
    fun `every track failing in the player stops the run and never retries`() {
        backend.source = listOf(track("a"), track("b"))
        play()
        session.onTrackFailed()
        session.onTrackFailed()
        session.onTrackFailed()
        session.skip()
        play()
        assertEquals(2, backend.loaded.size)
        assertEquals(listOf(SlideshowMusicFailure.ALL_TRACKS_FAILED), backend.failures)
        assertFalse(backend.soundOn)
    }

    @Test
    fun `an unreadable source is reported once`() {
        backend.source = null
        play()
        play()
        assertEquals(listOf(SlideshowMusicFailure.SOURCE_UNAVAILABLE), backend.failures)
    }

    @Test
    fun `a source without audio is reported`() {
        backend.source = emptyList()
        play()
        assertEquals(listOf(SlideshowMusicFailure.NO_AUDIO), backend.failures)
    }

    @Test
    fun `ending the run silences it and a late track end starts nothing`() {
        backend.source = listOf(track("a"), track("b"))
        play()
        session.update(null, maySound = false)
        session.onTrackEnded()
        session.skip()
        assertEquals(1, backend.loaded.size)
        assertEquals(1, backend.unloads)
        assertFalse(backend.soundOn)
        assertNull(backend.shownName)
    }

    @Test
    fun `a load finishing during a pause stays silent until the pause ends`() {
        backend.source = listOf(track("a"))
        val gate = CompletableDeferred<Unit>()
        backend.prepareGate = gate
        play()
        session.update(SOURCE_ID, maySound = false)
        gate.complete(Unit)
        assertFalse(backend.soundOn)
        assertNull(backend.shownName)
        play()
        assertTrue(backend.soundOn)
        assertEquals("a", backend.shownName)
    }

    @Test
    fun `a load superseded by the end of the run never reaches the player`() {
        backend.source = listOf(track("a"))
        val gate = CompletableDeferred<Unit>()
        backend.prepareGate = gate
        play()
        session.update(null, maySound = false)
        gate.complete(Unit)
        assertTrue(backend.loaded.isEmpty())
    }

    @Test
    fun `a new run forgets earlier failures`() {
        backend.source = listOf(track("a"))
        backend.unplayable.add(track("a").path)
        play()
        session.update(null, maySound = false)
        backend.unplayable.clear()
        play()
        assertEquals(listOf(track("a").path), backend.loaded)
    }

    @Test
    fun `music is wanted only by a running slideshow outside photos behind audio`() {
        fun wanted(active: Boolean, enabled: Boolean, audio: Boolean, photos: Boolean) =
            SlideshowMusicRules.wantedSource(active, enabled, SOURCE_ID, audio, photos)

        assertEquals(SOURCE_ID, wanted(active = true, enabled = true, audio = true, photos = false))
        assertNull(wanted(active = false, enabled = true, audio = true, photos = false))
        assertNull(wanted(active = true, enabled = false, audio = true, photos = false))
        assertNull(wanted(active = true, enabled = true, audio = false, photos = false))
        assertNull(wanted(active = true, enabled = true, audio = true, photos = true))
    }

    @Test
    fun `music sounds only beside a silent slide of an unpaused show`() {
        assertTrue(SlideshowMusicRules.maySound(paused = false, slideType = MediaType.IMAGE))
        assertTrue(SlideshowMusicRules.maySound(paused = false, slideType = MediaType.GIF))
        assertFalse(SlideshowMusicRules.maySound(paused = false, slideType = MediaType.VIDEO))
        assertFalse(SlideshowMusicRules.maySound(paused = false, slideType = MediaType.AUDIO))
        assertFalse(SlideshowMusicRules.maySound(paused = true, slideType = MediaType.IMAGE))
    }

    @Test
    fun `user pause silences playback while keeping track label visible and resumes on toggle or skip`() {
        backend.source = listOf(track("a"), track("b"))
        play()
        val initialTrack = backend.shownName
        assertTrue(backend.soundOn)
        assertFalse(session.isUserPaused)

        assertTrue(session.toggleUserPause())
        assertTrue(session.isUserPaused)
        assertFalse(backend.soundOn)
        assertEquals(initialTrack, backend.shownName)

        assertFalse(session.toggleUserPause())
        assertFalse(session.isUserPaused)
        assertTrue(backend.soundOn)
        assertEquals(initialTrack, backend.shownName)

        assertTrue(session.toggleUserPause())
        assertFalse(backend.soundOn)
        session.skip()
        assertFalse(session.isUserPaused)
        assertTrue(backend.soundOn)
        assertNotEquals(initialTrack, backend.shownName)
    }

    private companion object {
        const val SEED = 3
        const val SOURCE_ID = 1L
    }
}
