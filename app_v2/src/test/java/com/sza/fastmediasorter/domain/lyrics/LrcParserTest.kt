package com.sza.fastmediasorter.domain.lyrics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LrcParserTest {

    @Test
    fun parsesTagsAndSortsMultiStampLines() {
        val lyrics = LrcParser.parse("[ti:My Way]\n[ar:Sinatra]\n[00:10.50][00:01.00]And now\n[00:05]The end")!!
        assertEquals("My Way", lyrics.title)
        assertEquals("Sinatra", lyrics.artist)
        assertEquals(listOf(1_000L, 5_000L, 10_500L), lyrics.lines.map { it.timeMs })
        assertEquals("And now", lyrics.lines.first().text)
    }

    @Test
    fun dropsWordStampsAndBom() {
        val lyrics = LrcParser.parse("﻿[00:02.123]<00:02.123>The <00:03.00>end")!!
        assertEquals(2_123L, lyrics.lines.single().timeMs)
        assertEquals("The end", lyrics.lines.single().text)
    }

    @Test
    fun positiveOffsetShowsLinesEarlier() {
        val lyrics = LrcParser.parse("[offset:500]\n[00:02.00]Line")!!
        assertEquals(1_500L, lyrics.lines.single().timeMs)
    }

    @Test
    fun untimedTextIsNotSyncedLyrics() {
        assertNull(LrcParser.parse("Just some words\nwithout stamps"))
    }

    @Test
    fun lineIndexFollowsPosition() {
        val lyrics = LrcParser.parse("[00:01]a\n[00:05]b\n[00:09]c")!!
        assertEquals(-1, lyrics.lineIndexAt(500L))
        assertEquals(0, lyrics.lineIndexAt(1_000L))
        assertEquals(1, lyrics.lineIndexAt(8_999L))
        assertEquals(2, lyrics.lineIndexAt(60_000L))
    }
}
