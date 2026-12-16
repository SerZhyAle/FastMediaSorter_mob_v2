package com.sza.fastmediasorter.wear.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WearNowPlayingTest {

    @Test
    fun emptyRecordHasNoContent() {
        val empty = WearNowPlaying.EMPTY
        assertFalse(empty.hasContent)
        assertEquals("", empty.title)
        assertFalse(empty.isPlaying)
        assertNull(empty.streamUrl)
        assertNull(empty.fileTarget)
    }

    @Test
    fun blankTitleReportsNoContent() {
        val playing = WearNowPlaying(
            title = "   ",
            subtitle = "Artist",
            isPlaying = true,
            updatedAtEpochMs = 1000L
        )
        assertFalse(playing.hasContent)
    }

    @Test
    fun recordPreservesTitleWhenPlayingFlipsToFalse() {
        val playing = WearNowPlaying(
            title = "Track One",
            subtitle = "Artist Name",
            isPlaying = true,
            updatedAtEpochMs = 1000L
        )
        assertTrue(playing.hasContent)

        val stopped = playing.copy(isPlaying = false)
        assertTrue(stopped.hasContent)
        assertEquals("Track One", stopped.title)
        assertEquals("Artist Name", stopped.subtitle)
        assertFalse(stopped.isPlaying)
        assertNull(stopped.streamUrl)
    }

    @Test
    fun recordPreservesStreamUrlWhenPlayingFlipsToFalse() {
        val playing = WearNowPlaying(
            title = "Jazz FM",
            subtitle = null,
            isPlaying = true,
            updatedAtEpochMs = 2000L,
            streamUrl = "https://radio.example/jazz"
        )

        val stopped = playing.copy(isPlaying = false)
        assertTrue(stopped.hasContent)
        assertEquals("https://radio.example/jazz", stopped.streamUrl)
        assertFalse(stopped.isPlaying)
    }

    @Test
    fun recordPreservesFileTargetWhenPlayingFlipsToFalse() {
        val target = WearNowPlayingFileTarget(
            uri = "smb://nas/Music/song.mp3",
            name = "song.mp3",
            mimeType = "audio/mpeg",
            sourceId = "src-1"
        )
        val playing = WearNowPlaying(
            title = "Song",
            subtitle = "Artist",
            isPlaying = true,
            updatedAtEpochMs = 3000L,
            fileTarget = target
        )

        val stopped = playing.copy(isPlaying = false)
        assertTrue(stopped.hasContent)
        assertEquals(target, stopped.fileTarget)
        assertFalse(stopped.isPlaying)
    }
}
