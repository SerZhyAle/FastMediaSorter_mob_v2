package com.sza.fastmediasorter.ui.player.helpers

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PdfDocumentFindTest {

    private val reads = mutableListOf<Int>()

    private fun findOver(vararg counts: Int) = PdfDocumentFind(
        pageCount = { counts.size },
        readPage = { page, _ ->
            reads.add(page)
            PdfPageMatches(counts[page])
        },
    )

    private fun PdfFindHit?.position() = this?.let { it.pageIndex to it.matchIndex }

    @Test
    fun `start reads only as far as the first page with a match`() = runTest {
        val scanned = mutableListOf<Int>()

        val hit = findOver(0, 0, 2, 5).start("q", fromPage = 0, forward = true) { scanned.add(it) }

        assertEquals(2 to 0, hit.position())
        assertEquals(listOf(0, 1, 2), reads)
        assertEquals(listOf(1, 2), scanned)
    }

    @Test
    fun `start wraps around to a page before the anchor`() = runTest {
        val hit = findOver(1, 0, 0).start("q", fromPage = 1, forward = true) {}

        assertEquals(0 to 0, hit.position())
    }

    @Test
    fun `no match anywhere reads every page once`() = runTest {
        val find = findOver(0, 0, 0)

        assertNull(find.start("q", fromPage = 2, forward = true) {})
        assertNull(find.step(forward = true) {})
        assertEquals(listOf(2, 0, 1), reads)
    }

    @Test
    fun `forward steps walk a page, move to the next matching page and wrap`() = runTest {
        val find = findOver(2, 0, 1)
        find.start("q", fromPage = 0, forward = true) {}

        assertEquals(0 to 1, find.step(forward = true) {}.position())
        assertEquals(2 to 0, find.step(forward = true) {}.position())
        assertEquals(0 to 0, find.step(forward = true) {}.position())
    }

    @Test
    fun `backward step lands on the last match of the previous matching page`() = runTest {
        val find = findOver(1, 0, 3)
        find.start("q", fromPage = 0, forward = true) {}

        assertEquals(2 to 2, find.step(forward = false) {}.position())
    }

    @Test
    fun `cancelled step keeps the held match`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val find = PdfDocumentFind(
            pageCount = { 2 },
            readPage = { page, _ ->
                if (page == 1) gate.await()
                PdfPageMatches(1)
            },
        )
        find.start("q", fromPage = 0, forward = true) {}
        val job = launch { find.step(forward = true) {} }
        runCurrent()

        job.cancelAndJoin()

        assertEquals(0 to 0, find.hit.position())
    }

    @Test
    fun `match ranges ignore case and fold whitespace runs`() {
        assertEquals(listOf(0..10, 12..24), findPdfTextRanges("Hello\nworld hello   World", "hello world"))
        assertEquals(listOf(0..5), findPdfTextRanges("Привет мир", " привет "))
        assertEquals(listOf(0..2), findPdfTextRanges("a.b axb", "a.b"))
        assertEquals(emptyList<IntRange>(), findPdfTextRanges("anything", "   "))
    }

    @Test
    fun `boxes are cut out of the words a match touches`() {
        val words = listOf(
            PdfWord(start = 0, end = 4, box = PdfMarkBox(0f, 0f, 0.4f, 0.1f)),
            PdfWord(start = 5, end = 9, box = PdfMarkBox(0.5f, 0f, 0.9f, 0.1f)),
        )

        val boxes = pdfMatchBoxes(listOf(2..6), words).single()

        assertEquals(2, boxes.size)
        assertEquals(0.2f, boxes[0].left, TOLERANCE)
        assertEquals(0.4f, boxes[0].right, TOLERANCE)
        assertEquals(0.5f, boxes[1].left, TOLERANCE)
        assertEquals(0.7f, boxes[1].right, TOLERANCE)
    }

    private companion object {
        const val TOLERANCE = 0.0001f
    }
}
