package com.sza.fastmediasorter.ui.player.helpers

import org.junit.Assert.assertEquals
import org.junit.Test

class BackgroundMusicTrackFormatterTest {

    @Test
    fun `collapses spaced double hyphen separator into single hyphen`() {
        assertEquals(
            "\u266A Aries - Exhibit S v",
            BackgroundMusicTrackFormatter.formatTrackLabel("Aries - - Exhibit S v")
        )
    }

    @Test
    fun `collapses adjacent double and triple hyphens`() {
        assertEquals(
            "\u266A Artist - Title",
            BackgroundMusicTrackFormatter.formatTrackLabel("Artist -- Title")
        )
        assertEquals(
            "\u266A Artist - Title",
            BackgroundMusicTrackFormatter.formatTrackLabel("Artist - - - Title")
        )
    }

    @Test
    fun `preserves single hyphen and compound words`() {
        assertEquals(
            "\u266A Jean-Michel Jarre - Oxygene",
            BackgroundMusicTrackFormatter.formatTrackLabel("Jean-Michel Jarre - Oxygene")
        )
    }

    @Test
    fun `returns empty string for null or blank input`() {
        assertEquals("", BackgroundMusicTrackFormatter.formatTrackLabel(null))
        assertEquals("", BackgroundMusicTrackFormatter.formatTrackLabel("   "))
    }
}
