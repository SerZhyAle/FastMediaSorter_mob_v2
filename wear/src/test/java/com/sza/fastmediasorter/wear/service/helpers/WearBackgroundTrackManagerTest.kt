package com.sza.fastmediasorter.wear.service.helpers

import android.net.Uri
import androidx.media3.common.Player
import com.sza.fastmediasorter.wear.domain.model.WearMediaFile
import com.sza.fastmediasorter.wear.domain.playback.NetworkAudioCopy
import com.sza.fastmediasorter.wear.domain.playback.NetworkAudioCopyManager
import com.sza.fastmediasorter.wear.domain.repository.PlaybackSetManager
import com.sza.fastmediasorter.wear.ui.player.helpers.NetworkAudioTrackManager
import com.sza.fastmediasorter.wear.util.GrowingFile
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException

private const val TRACK_SIZE_BYTES = 1_024L
private const val SOURCE_ID = "sftp-source-1"

/**
 * FMSAND-5579: proves background NEXT/PREVIOUS on network audio sets goes through the growing-copy path,
 * holds a waiting state until first bytes arrive, prefetches the successor once whole, and releases copies
 * cleanly on rapid skips, failures and teardown.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WearBackgroundTrackManagerTest {

    private val started = mutableListOf<NetworkAudioCopy>()
    private val released = mutableListOf<NetworkAudioCopy>()
    private val copiesByUri = mutableMapOf<String, NetworkAudioCopy>()

    private val copies: NetworkAudioCopyManager = mockk(relaxed = true) {
        every { start(any()) } answers {
            NetworkAudioCopy(GrowingFile(File("bg-copy-${started.size}.mp3"))).also {
                started += it
                copiesByUri[it.mediaUri] = it
            }
        }
        every { claim(any()) } answers { copiesByUri[firstArg()] }
        every { release(any()) } answers { released += firstArg<NetworkAudioCopy>() }
    }

    private val playbackSetManager = PlaybackSetManager()
    private val waitingFiles = mutableListOf<WearMediaFile>()
    private val directFiles = mutableListOf<WearMediaFile>()
    private val playedCopies = mutableListOf<Pair<WearMediaFile, NetworkAudioCopy>>()
    private val failedFiles = mutableListOf<Pair<WearMediaFile, Throwable>>()

    private val host = object : WearBackgroundTrackManager.Host {
        override fun onStartWaiting(file: WearMediaFile, sourceId: String) {
            waitingFiles += file
        }

        override fun onPlayDirect(file: WearMediaFile) {
            directFiles += file
        }

        override fun onPlayNetworkCopy(file: WearMediaFile, copy: NetworkAudioCopy, sourceId: String) {
            playedCopies += file to copy
        }

        override fun onLoadFailed(file: WearMediaFile, error: Throwable) {
            failedFiles += file to error
        }
    }

    private fun TestScope.createManager(): WearBackgroundTrackManager = WearBackgroundTrackManager(
        scope = this,
        playbackSetManager = playbackSetManager,
        networkTrack = NetworkAudioTrackManager(copies),
        host = host
    )

    private fun mediaFile(id: Long, name: String, uriText: String = "sftp://host/$name"): WearMediaFile {
        val uri = mockk<Uri>(relaxed = true) {
            every { this@mockk.toString() } returns uriText
        }
        return WearMediaFile(
            id = id,
            name = name,
            uri = uri,
            mimeType = "audio/mpeg",
            size = TRACK_SIZE_BYTES,
            dateModified = 0L
        )
    }

    @Test
    fun `local set without source id plays directly without waiting`() = runTest {
        val manager = createManager()
        val track = mediaFile(1L, "local.mp3", "content://media/1")
        manager.onHandedOffItem(mediaUri = "content://media/1", sourceId = null, currentFile = track)

        manager.playFile(track)
        advanceUntilIdle()

        assertFalse(manager.isWaitingForNetworkTrack)
        assertEquals(listOf(track), directFiles)
        assertTrue(started.isEmpty())
    }

    @Test
    fun `network set enters waiting state and plays growing copy on first bytes`() = runTest {
        val manager = createManager()
        val track1 = mediaFile(1L, "a.mp3")
        val track2 = mediaFile(2L, "b.mp3")
        playbackSetManager.publish(listOf(track1, track2), 0)
        val handedCopy = NetworkAudioCopy(GrowingFile(File("handed.mp3")))
        copiesByUri[handedCopy.mediaUri] = handedCopy
        manager.onHandedOffItem(handedCopy.mediaUri, SOURCE_ID, track1)

        manager.playFile(track2)
        advanceUntilIdle()

        assertTrue(manager.isWaitingForNetworkTrack)
        assertEquals(listOf(track2), waitingFiles)
        assertTrue(playedCopies.isEmpty())
        assertEquals(listOf(handedCopy), released)

        started.single().content.append(1)
        advanceUntilIdle()

        assertFalse(manager.isWaitingForNetworkTrack)
        assertEquals(1, playedCopies.size)
        assertSame(track2, playedCopies.single().first)
        assertSame(started.single(), playedCopies.single().second)
        manager.release()
    }

    @Test
    fun `rapid NEXT cancels prior open and releases its copy`() = runTest {
        val manager = createManager()
        val track1 = mediaFile(1L, "a.mp3")
        val track2 = mediaFile(2L, "b.mp3")
        val track3 = mediaFile(3L, "c.mp3")
        playbackSetManager.publish(listOf(track1, track2, track3), 0)
        manager.onHandedOffItem("file:///initial.mp3", SOURCE_ID, track1)

        manager.playFile(track2)
        advanceUntilIdle()
        manager.playFile(track3)
        advanceUntilIdle()

        assertEquals("prior pending copy must be released", listOf(started[0]), released)
        assertTrue(manager.isWaitingForNetworkTrack)

        started[1].content.append(1)
        advanceUntilIdle()

        assertFalse(manager.isWaitingForNetworkTrack)
        assertEquals(1, playedCopies.size)
        assertSame(track3, playedCopies.single().first)
        assertSame(started[1], playedCopies.single().second)
        manager.release()
    }

    @Test
    fun `open failure clears waiting state and reports failure to host`() = runTest {
        val manager = createManager()
        val track = mediaFile(1L, "broken.mp3")
        manager.onHandedOffItem("file:///initial.mp3", SOURCE_ID, null)

        manager.playFile(track)
        advanceUntilIdle()
        started.single().content.fail(IOException("sftp refused"))
        advanceUntilIdle()

        assertFalse(manager.isWaitingForNetworkTrack)
        assertEquals(1, failedFiles.size)
        assertEquals("sftp refused", failedFiles.single().second.message)
        assertEquals(started, released)
    }

    @Test
    fun `handed off network copy prefetches successor after copy completes and NEXT reuses it`() = runTest {
        val manager = createManager()
        val track1 = mediaFile(1L, "a.mp3")
        val track2 = mediaFile(2L, "b.mp3")
        playbackSetManager.publish(listOf(track1, track2), 0)
        val handedCopy = NetworkAudioCopy(GrowingFile(File("handed.mp3")))
        copiesByUri[handedCopy.mediaUri] = handedCopy

        manager.onHandedOffItem(handedCopy.mediaUri, SOURCE_ID, track1)
        advanceUntilIdle()
        assertTrue("must not prefetch while current track is still copying", started.isEmpty())

        handedCopy.content.append(1)
        handedCopy.content.complete()
        advanceUntilIdle()
        assertEquals("next track must start prefetching once current finishes", 1, started.size)

        val prefetched = started.single()
        prefetched.content.append(1)
        val next = playbackSetManager.next()!!
        manager.playFile(next)
        advanceUntilIdle()

        assertEquals("NEXT must reuse prefetched copy without starting a second download", 1, started.size)
        assertSame(prefetched, playedCopies.single().second)
        assertFalse(manager.isWaitingForNetworkTrack)
        manager.release()
    }

    @Test
    fun `release cancels pending load and releases held copy`() = runTest {
        val manager = createManager()
        val track = mediaFile(1L, "a.mp3")
        manager.onHandedOffItem("file:///initial.mp3", SOURCE_ID, null)

        manager.playFile(track)
        advanceUntilIdle()
        manager.release()
        advanceUntilIdle()

        assertFalse(manager.isWaitingForNetworkTrack)
        assertEquals(started, released)
        assertTrue(playedCopies.isEmpty())
        assertTrue(failedFiles.isEmpty())
    }

    @Test
    fun `set player delegates NEXT and PREVIOUS through onSelectFile`() {
        val track1 = mediaFile(1L, "a.mp3")
        val track2 = mediaFile(2L, "b.mp3")
        playbackSetManager.publish(listOf(track1, track2), 0)
        val selected = mutableListOf<WearMediaFile>()
        val rawPlayer = mockk<Player>(relaxed = true) {
            every { currentPosition } returns 0L
            every { maxSeekToPreviousPosition } returns 3_000L
        }
        val setPlayer = WearPlaybackSetPlayer(rawPlayer, playbackSetManager, onSelectFile = selected::add)

        setPlayer.seekToNext()
        setPlayer.seekToPrevious()

        assertEquals(listOf(track2, track1), selected)
    }
}
