package com.sza.fastmediasorter.ui.calculator.helpers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CalculatorKeyHintFitTest {

    private val metrics = KeyHintMetrics(
        symbolSizePx = 84f,
        minSymbolSizePx = 54f,
        hintSizePx = 35f,
        hintWidthPx = 60f,
        lineRatio = 1.17f,
    )

    @Test
    fun `roomy key keeps the full symbol size`() {
        assertEquals(84f, hintedSymbolSize(metrics, freeWidthPx = 264, freeHeightPx = 168)!!, 0f)
    }

    @Test
    fun `low key shrinks the symbol until both lines fit`() {
        val size = hintedSymbolSize(metrics, freeWidthPx = 126, freeHeightPx = 126)!!

        assertTrue((size + metrics.hintSizePx) * metrics.lineRatio <= 126f)
    }

    @Test
    fun `caption wider than the key is left out`() {
        assertNull(hintedSymbolSize(metrics.copy(hintWidthPx = 170f), freeWidthPx = 126, freeHeightPx = 168))
    }

    @Test
    fun `key too low for a readable symbol shows no caption`() {
        assertNull(hintedSymbolSize(metrics, freeWidthPx = 264, freeHeightPx = 80))
    }

    @Test
    fun `key not laid out yet is not judged`() {
        assertEquals(84f, hintedSymbolSize(metrics, freeWidthPx = 0, freeHeightPx = 0)!!, 0f)
    }
}
