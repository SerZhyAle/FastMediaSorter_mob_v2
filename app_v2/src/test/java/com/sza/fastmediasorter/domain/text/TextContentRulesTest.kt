package com.sza.fastmediasorter.domain.text

import com.sza.fastmediasorter.utils.CharsetDetector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TextContentRulesTest {

    @Test
    fun `offsets of a CRLF page map past the line number gutter`() {
        val source = "one\r\ntwo"
        val numbered = LineNumberedText.of(source, 9)

        assertEquals(" 9 │ one\n10 │ two", numbered.display)
        assertEquals('t', numbered.display[numbered.displayedOffset(source.indexOf('t'))])
    }

    @Test
    fun `bytes full of controls are binary and an ordinary log is not`() {
        val binary = ByteArray(256) { it.toByte() }
        val log = "\u001B[32mok\u001B[0m\r\n\tdone\u000C".toByteArray()

        assertTrue(BinaryContentDetector.isBinary(binary, Charsets.ISO_8859_1))
        assertFalse(BinaryContentDetector.isBinary(log, Charsets.UTF_8))
        assertFalse(BinaryContentDetector.isBinary(ByteArray(0), Charsets.UTF_8))
    }

    @Test
    fun `a probe cut inside a character is still UTF-8`() {
        val bytes = "абв".toByteArray()
        val cut = bytes.copyOf(bytes.size - 1)

        assertEquals(Charsets.UTF_8, CharsetDetector.detectByHeuristic(cut, truncated = true))
    }
}
