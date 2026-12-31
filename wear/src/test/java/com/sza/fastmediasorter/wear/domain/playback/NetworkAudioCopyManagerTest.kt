package com.sza.fastmediasorter.wear.domain.playback

import android.content.Context
import android.net.Uri
import com.sza.fastmediasorter.wear.domain.model.WearMediaFile
import com.sza.fastmediasorter.wear.domain.repository.SelectedMedia
import com.sza.fastmediasorter.wear.domain.usecase.DownloadNetworkFileUseCase
import com.sza.fastmediasorter.wear.util.GrowingFile
import com.sza.fastmediasorter.wear.util.MediaCacheEvictor
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * FMSAND-4490: a copy lives exactly as long as somebody plays it. Too short cuts the sound the background service took
 * over, too long keeps the connection and the file after the wearer left.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NetworkAudioCopyManagerTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val context: Context = mockk(relaxed = true) {
        every { cacheDir } answers { temporaryFolder.root }
    }

    /** Writes a few bytes and then hangs, as a copy over a slow link does. */
    private val download: DownloadNetworkFileUseCase = mockk {
        coEvery { copyInto(any(), any()) } coAnswers {
            val target = secondArg<GrowingFile>()
            target.file.writeBytes(ByteArray(FIRST_BYTES))
            target.append(FIRST_BYTES)
            awaitCancellation()
        }
    }

    private fun manager(scope: CoroutineScope) = NetworkAudioCopyManager(download, context, scope)

    private fun selection(name: String = "a.mp3") = SelectedMedia(
        file = WearMediaFile(
            id = 1L,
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
    fun `the last holder to leave stops the copy and deletes the file`() = runTest {
        val manager = manager(this)
        val copy = manager.start(selection())
        assertSame(copy, manager.claim(copy.mediaUri))
        advanceUntilIdle()

        manager.release(copy)
        advanceUntilIdle()
        assertTrue("another holder still plays it", copy.content.file.exists())
        assertTrue(MediaCacheEvictor.isPinned(copy.content.file))

        manager.release(copy)
        advanceUntilIdle()
        assertFalse(copy.content.file.exists())
        assertFalse(MediaCacheEvictor.isPinned(copy.content.file))
        assertFalse("a waiting reader has to hear of it", copy.content.awaitEnd())
        assertNull(manager.claim(copy.mediaUri))
    }

    @Test
    fun `a copy handed over waits for the service, then belongs to it`() = runTest {
        val manager = manager(this)
        val copy = manager.start(selection())
        manager.handOver(copy)
        manager.release(copy)
        advanceUntilIdle()
        assertTrue("the screen is gone and the service has not started", copy.content.file.exists())

        assertSame(copy, manager.claim(copy.mediaUri))
        manager.release(copy)
        advanceUntilIdle()

        assertFalse("the service was its only holder", copy.content.file.exists())
    }

    @Test
    fun `a copy handed over twice is held once`() = runTest {
        val manager = manager(this)
        val copy = manager.start(selection())
        manager.handOver(copy)
        manager.handOver(copy)
        manager.claim(copy.mediaUri)

        manager.release(copy)
        manager.release(copy)
        advanceUntilIdle()

        assertFalse(copy.content.file.exists())
    }

    @Test
    fun `a cancelled hand-over releases its extra hold without discarding the active copy`() = runTest {
        val manager = manager(this)
        val copy = manager.start(selection())
        manager.handOver(copy)
        manager.cancelHandOver(copy)
        advanceUntilIdle()

        assertTrue("the screen still holds the copy", copy.content.file.exists())

        manager.release(copy)
        advanceUntilIdle()

        assertFalse("cancelling the unclaimed hand-over left no extra hold behind", copy.content.file.exists())
    }

    @Test
    fun `two copies of one track never share a file and keep its extension`() = runTest {
        val manager = manager(this)
        val first = manager.start(selection("song.FLAC"))
        val second = manager.start(selection("song.FLAC"))

        assertNotEquals(first.content.file, second.content.file)
        assertEquals("FLAC", first.content.file.extension)
        manager.release(first)
        manager.release(second)
        advanceUntilIdle()
    }

    @Test
    fun `what a dead process left behind is removed and cached downloads are not`() = runTest {
        val folder = File(temporaryFolder.root, DownloadNetworkFileUseCase.Kind.AUDIO.cacheDirName).apply { mkdirs() }
        val leftover = File(folder, "play-900.mp3").apply { writeText("partial") }
        val cached = File(folder, "123_song.mp3").apply { writeText("whole") }
        val manager = manager(this)

        val copy = manager.start(selection())
        advanceUntilIdle()

        assertFalse(leftover.exists())
        assertTrue(cached.exists())
        assertTrue(copy.content.file.exists())
        manager.release(copy)
        advanceUntilIdle()
    }

    private companion object {
        const val FIRST_BYTES = 16
    }
}
