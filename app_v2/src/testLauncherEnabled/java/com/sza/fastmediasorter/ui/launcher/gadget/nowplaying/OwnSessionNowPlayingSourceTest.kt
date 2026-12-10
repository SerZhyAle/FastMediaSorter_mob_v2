package com.sza.fastmediasorter.ui.launcher.gadget.nowplaying

import android.content.Context
import com.sza.fastmediasorter.ui.player.AudioPlaybackService
import com.sza.fastmediasorter.widget.AudioNowPlayingSnapshotStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * S5318: [OwnSessionNowPlayingSource] must report inactive when [AudioPlaybackService] is stopped,
 * even if a stale snapshot remains persisted on disk.
 */
@Suppress("FunctionNaming")
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OwnSessionNowPlayingSourceTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        AudioNowPlayingSnapshotStore.dropCacheForTest()
        AudioPlaybackService.isRunning = false
    }

    @After
    fun tearDown() {
        AudioPlaybackService.isRunning = false
        AudioNowPlayingSnapshotStore.clear(context)
        AudioNowPlayingSnapshotStore.dropCacheForTest()
    }

    private fun staleSnapshot() = AudioNowPlayingSnapshotStore.Snapshot(
        active = true,
        title = "test.flac",
        artist = "Artist",
        isPlaying = true,
        mediaUri = "/music/test.flac",
        resourceId = 10L,
    )

    @Test
    fun `read returns inactive state when AudioPlaybackService is not running`() {
        AudioNowPlayingSnapshotStore.persist(context, staleSnapshot())
        AudioNowPlayingSnapshotStore.dropCacheForTest()
        AudioPlaybackService.isRunning = false

        val state = OwnSessionNowPlayingSource(context).read()

        assertFalse(state.active)
        assertFalse(state.isPlaying)
        assertFalse(state.canControl)
        assertEquals("", state.title)
    }

    @Test
    fun `read returns active snapshot when AudioPlaybackService is running`() {
        AudioNowPlayingSnapshotStore.persist(context, staleSnapshot())
        AudioNowPlayingSnapshotStore.dropCacheForTest()
        AudioPlaybackService.isRunning = true

        val state = OwnSessionNowPlayingSource(context).read()

        assertTrue(state.active)
        assertTrue(state.isPlaying)
        assertTrue(state.canControl)
        assertEquals("test.flac", state.title)
    }
}
