package com.sza.fastmediasorter.wear.ui.player.helpers

import android.net.Uri
import com.sza.fastmediasorter.wear.domain.model.WearMediaFile
import com.sza.fastmediasorter.wear.domain.playback.NetworkAudioCopy
import com.sza.fastmediasorter.wear.domain.repository.SelectedMedia
import com.sza.fastmediasorter.wear.util.GrowingFile
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * S4471: what has to hold is the hand-over - a fetch is started once per file, the load that follows
 * receives exactly that fetch, and a fetch for another file is never mistaken for it.
 */
class AudioPrefetchManagerTest {

    private val fetched = mutableListOf<String>()
    private val released = mutableListOf<String>()

    private fun selection(name: String, sourceId: String = "source") = SelectedMedia(
        file = WearMediaFile(
            id = name.hashCode().toLong(),
            name = name,
            uri = mockk<Uri>(relaxed = true),
            mimeType = "audio/mpeg",
            size = 1024L,
            dateModified = 0L
        ),
        isNetworkSource = true,
        streamUri = "sftp://host/$name",
        sourceId = sourceId
    )

    private val manager = AudioPrefetchManager(
        start = { chosen ->
            fetched.add(chosen.file.name)
            NetworkAudioCopy(GrowingFile(File(chosen.file.name)))
        },
        release = { copy -> released.add(copy.content.file.name) }
    )

    @Test
    fun `a repeated prefetch of the same file fetches once`() {
        manager.prefetch(selection("b.mp3"))
        manager.prefetch(selection("b.mp3"))

        assertEquals(listOf("b.mp3"), fetched)
        assertTrue(released.isEmpty())
    }

    @Test
    fun `take hands the fetch over once`() {
        manager.prefetch(selection("b.mp3"))

        val taken = manager.take(selection("b.mp3"))

        assertEquals("b.mp3", taken?.content?.file?.name)
        assertNull(manager.take(selection("b.mp3")))
    }

    @Test
    fun `a copy handed over is not released by a later cancel`() {
        manager.prefetch(selection("b.mp3"))
        manager.take(selection("b.mp3"))

        manager.cancel()

        assertTrue(released.isEmpty())
    }

    @Test
    fun `take of another file or another source finds nothing`() {
        manager.prefetch(selection("b.mp3"))

        assertNull(manager.take(selection("c.mp3")))
        assertNull(manager.take(selection("b.mp3", sourceId = "other")))
        assertNotNull(manager.take(selection("b.mp3")))
    }

    @Test
    fun `a fetch of another file releases the held one`() {
        manager.prefetch(selection("b.mp3"))

        manager.prefetch(selection("c.mp3"))

        assertEquals(listOf("b.mp3"), released)
    }

    @Test
    fun `cancel releases and forgets the held fetch`() {
        manager.prefetch(selection("b.mp3"))

        manager.cancel()

        assertEquals(listOf("b.mp3"), released)
        assertNull(manager.take(selection("b.mp3")))
    }
}
