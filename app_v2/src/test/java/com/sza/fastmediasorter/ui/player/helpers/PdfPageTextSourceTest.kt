package com.sza.fastmediasorter.ui.player.helpers

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PdfPageTextSourceTest {

    @Test
    fun `native layer wins and is read once per page`() = runTest {
        var nativeReads = 0
        var recognitions = 0
        val source = PdfPageTextSource(
            scope = this,
            readNative = {
                nativeReads++
                "native text"
            },
            recognize = {
                recognitions++
                PdfPageContent("recognised")
            },
        )

        assertEquals(PdfPageContent("native text", isNative = true), source.contentOf(0))
        assertEquals(PdfPageContent("native text", isNative = true), source.contentOf(0))
        assertEquals(1, nativeReads)
        assertEquals(0, recognitions)
    }

    @Test
    fun `blank native layer falls back to recognition`() = runTest {
        val source = PdfPageTextSource(
            scope = this,
            readNative = { "" },
            recognize = { PdfPageContent("scanned $it") },
        )

        assertEquals("scanned 2", source.contentOf(2)?.text)
    }

    @Test
    fun `failed recognition is tried again`() = runTest {
        var recognitions = 0
        val source = PdfPageTextSource(
            scope = this,
            readNative = { "" },
            recognize = {
                recognitions++
                if (recognitions == 1) null else PdfPageContent("installed")
            },
        )

        assertNull(source.contentOf(0))
        assertEquals("installed", source.contentOf(0)?.text)
    }

    @Test
    fun `recognition that found nothing is not repeated`() = runTest {
        var recognitions = 0
        val source = PdfPageTextSource(
            scope = this,
            readNative = { "" },
            recognize = {
                recognitions++
                PdfPageContent("")
            },
        )

        source.contentOf(0)
        source.contentOf(0)

        assertEquals(1, recognitions)
    }

    @Test
    fun `recognition can be left out`() = runTest {
        var recognitions = 0
        val source = PdfPageTextSource(
            scope = this,
            readNative = { "" },
            recognize = {
                recognitions++
                PdfPageContent("recognised")
            },
        )

        assertNull(source.contentOf(0, mayRecognize = false))
        assertEquals(0, recognitions)
    }

    @Test
    fun `clear forgets cached pages`() = runTest {
        var document = "first"
        val source = PdfPageTextSource(scope = this, readNative = { document }, recognize = { null })

        assertEquals("first", source.contentOf(0)?.text)
        document = "second"
        source.clear()
        assertEquals("second", source.contentOf(0)?.text)
    }
}
