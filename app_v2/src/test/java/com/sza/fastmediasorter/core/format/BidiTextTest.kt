package com.sza.fastmediasorter.core.format

import org.junit.Assert.assertEquals
import org.junit.Test

class BidiTextTest {

    @Test
    fun `left-to-right text is returned unchanged`() {
        assertEquals("photo.jpg", BidiText.isolateFileName("photo.jpg"))
        assertEquals("2025-08-02 18:03", BidiText.forceLtrNumbers("2025-08-02 18:03"))
        assertEquals("640x480 • 23 KB", BidiText.joinSegments(listOf("640x480", "23 KB")))
    }

    @Test
    fun `right-to-left file name keeps its extension outside the isolated stem`() {
        assertEquals(
            "\u200E\u2068صورة (2)\u2069.jpg",
            BidiText.isolateFileName("صورة (2).jpg"),
        )
    }

    @Test
    fun `right-to-left name without an extension is returned unchanged`() {
        assertEquals("صورة", BidiText.isolateFileName("صورة"))
    }

    @Test
    fun `date in Arabic digits is forced left to right`() {
        val date = "٢٠٢٥-٠٨"

        assertEquals("\u2066\u202D$date\u202C\u2069", BidiText.forceLtrNumbers(date))
    }

    @Test
    fun `segments with Arabic digits are isolated one by one`() {
        assertEquals(
            "\u2068640x480\u2069 • \u2068٧ MB\u2069",
            BidiText.joinSegments(listOf("640x480", "٧ MB")),
        )
    }
}
