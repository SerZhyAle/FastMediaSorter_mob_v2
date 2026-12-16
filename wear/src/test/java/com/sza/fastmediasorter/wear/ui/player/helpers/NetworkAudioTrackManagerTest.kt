package com.sza.fastmediasorter.wear.ui.player.helpers

import android.net.Uri
import com.sza.fastmediasorter.wear.domain.model.WearMediaFile
import com.sza.fastmediasorter.wear.domain.playback.NetworkAudioCopy
import com.sza.fastmediasorter.wear.domain.playback.NetworkAudioCopyManager
import com.sza.fastmediasorter.wear.domain.repository.PlaybackSetManager
import com.sza.fastmediasorter.wear.domain.repository.SelectedMedia
import com.sza.fastmediasorter.wear.domain.usecase.DownloadNetworkFileUseCase
import com.sza.fastmediasorter.wear.util.GrowingFile
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException

/**
 * FMSAND-4490: whatever the screen takes it gives back exactly once, whichever way it leaves the track - a page turn, a
 * failure, a wait that was cancelled - because a copy nobody gives back keeps its connection open for good.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NetworkAudioTrackManagerTest {

    private val started = mutableListOf<NetworkAudioCopy>()
    private val released = mutableListOf<NetworkAudioCopy>()

    private val copies: NetworkAudioCopyManager = mockk(relaxed = true) {
        every { start(any()) } answers {
            NetworkAudioCopy(GrowingFile(File("copy-${started.size}.mp3"))).also { started += it }
        }
        every { release(any()) } answers {
            released += firstArg<NetworkAudioCopy>()
        }
    }
    private val tracks = NetworkAudioTrackManager(copies)

    private fun selection(name: String) = SelectedMedia(
        file = WearMediaFile(
            id = name.hashCode().toLong(),
            name = name,
            uri = mockk<Uri>(relaxed = true),
            mimeType = "audio/mpeg",
            size = 0L,
            dateModified = 0L
        ),
        isNetworkSource = true,
        streamUri = "sftp://host/$name",
        sourceId = "source"
    )

    @Test
    fun `a track opens on its first bytes`() = runTest {
        val opening = launch { assertTrue(tracks.open(selection("a.mp3")).isSuccess) }
        advanceUntilIdle()
        assertFalse("nothing arrived yet", opening.isCompleted)

        started.single().content.append(1)
        advanceUntilIdle()

        assertTrue(opening.isCompleted)
        assertEquals(1L, tracks.copiedBytes)
    }

    @Test
    fun `the next track is the copy fetched ahead and the previous one is let go`() = runTest {
        open("a.mp3")
        tracks.prefetch(selection("b.mp3"))
        started.last().content.append(1)

        val next = tracks.open(selection("b.mp3")).getOrThrow()

        assertEquals("nothing may be fetched twice", 2, started.size)
        assertSame(started[1], next)
        assertEquals(listOf(started[0]), released)
    }

    @Test
    fun `a copy fetched ahead that broke is fetched again`() = runTest {
        tracks.prefetch(selection("b.mp3"))
        started[0].content.append(1)
        started[0].content.fail(IOException("link lost"))

        val opening = launch { assertTrue(tracks.open(selection("b.mp3")).isSuccess) }
        advanceUntilIdle()
        started[1].content.append(1)
        advanceUntilIdle()

        assertTrue(opening.isCompleted)
        assertEquals(listOf(started[0]), released)
    }

    @Test
    fun `opening another track drops what was fetched ahead`() = runTest {
        tracks.prefetch(selection("b.mp3"))

        val opening = launch { tracks.open(selection("c.mp3")) }
        advanceUntilIdle()

        assertEquals("two copies must not share the link", listOf(started[0]), released)
        opening.cancel()
    }

    @Test
    fun `a file that cannot be opened is a failure and holds nothing`() = runTest {
        val opening = launch {
            assertEquals("refused", tracks.open(selection("a.mp3")).exceptionOrNull()?.message)
        }
        advanceUntilIdle()
        started.single().content.fail(IOException("refused"))
        advanceUntilIdle()

        assertTrue(opening.isCompleted)
        assertFalse(tracks.isOpen)
        assertEquals(started, released)
    }

    @Test
    fun `a wait cancelled by leaving is given back`() = runTest {
        val opening = launch { tracks.open(selection("a.mp3")) }
        advanceUntilIdle()

        opening.cancel()
        tracks.close()
        advanceUntilIdle()

        assertEquals(started, released)
    }

    @Test
    fun `a returning screen that still holds the track does not claim it again`() = runTest {
        val playing = open("a.mp3")

        assertSame(playing, tracks.adopt(playing.mediaUri))
        tracks.close()

        assertEquals(listOf(playing), released)
    }

    @Test
    fun `a session that moved on leaves the old track behind`() = runTest {
        open("a.mp3")
        every { copies.claim("content://media/7") } returns null

        assertNull(tracks.adopt("content://media/7"))

        assertEquals(started, released)
    }

    @Test
    fun `handOver cancels ahead prefetch so background service owns prefetching`() = runTest {
        val playing = open("a.mp3")
        tracks.prefetch(selection("b.mp3"))

        tracks.handOver()

        assertEquals(listOf(started[1]), released)
        verify(exactly = 1) { copies.handOver(playing) }
    }

    @Test
    fun `nextNetworkAudioPrefetchSelection respects set order, size cap and loop mode`() {
        val track1 = sizedSelection("a.mp3", 10L)
        val track2 = sizedSelection("b.mp3", 20L)
        val setManager = PlaybackSetManager().apply { publish(listOf(track1.file, track2.file), 0) }

        val next = nextNetworkAudioPrefetchSelection(track1, setManager, isLooping = false)
        assertEquals(track2.file.id, next?.file?.id)
        assertNull(nextNetworkAudioPrefetchSelection(track1, setManager, isLooping = true))

        val huge = sizedSelection("huge.mp3", DownloadNetworkFileUseCase.Kind.AUDIO.capBytes)
        setManager.publish(listOf(track1.file, huge.file), 0)
        assertNull(nextNetworkAudioPrefetchSelection(track1, setManager, isLooping = false))
    }

    private fun sizedSelection(name: String, sizeBytes: Long) = SelectedMedia(
        file = WearMediaFile(
            id = name.hashCode().toLong(),
            name = name,
            uri = mockk<Uri>(relaxed = true) { every { this@mockk.toString() } returns "sftp://host/$name" },
            mimeType = "audio/mpeg",
            size = sizeBytes,
            dateModified = 0L
        ),
        isNetworkSource = true,
        streamUri = "sftp://host/$name",
        sourceId = "source"
    )

    private suspend fun open(name: String): NetworkAudioCopy {
        tracks.prefetch(selection(name))
        started.last().content.append(1)
        return tracks.open(selection(name)).getOrThrow()
    }
}
