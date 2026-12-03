package com.sza.fastmediasorter.ui.player.helpers

import kotlinx.coroutines.yield

/** A box on a PDF page as fractions of the page, so it holds for a render of any size. */
internal data class PdfMarkBox(val left: Float, val top: Float, val right: Float, val bottom: Float)

/** One word of a page text: the characters it owns ([end] exclusive) and where it sits. */
internal data class PdfWord(val start: Int, val end: Int, val box: PdfMarkBox)

/** Matches of one page; [marks] holds the boxes of match N at index N and is shorter where geometry is unknown. */
internal data class PdfPageMatches(val count: Int, val marks: List<List<PdfMarkBox>> = emptyList())

/** The match find stands on. */
internal data class PdfFindHit(val pageIndex: Int, val matchIndex: Int, val matches: PdfPageMatches) {
    val currentMarks: List<PdfMarkBox> get() = matches.marks.getOrNull(matchIndex).orEmpty()
}

/**
 * Find across the pages of one document. Pages are read only as far as the next match, so an answer never
 * waits for the whole document - on a scanned file every page costs a recognition pass.
 *
 * [hit] moves only when a read completes: a cancelled step leaves the previous match standing.
 */
internal class PdfDocumentFind(
    private val pageCount: () -> Int,
    private val readPage: suspend (pageIndex: Int, query: String) -> PdfPageMatches,
) {
    var hit: PdfFindHit? = null
        private set
    var query: String = ""
        private set

    /** Looks for [query] from [fromPage] on, going once around the document. */
    suspend fun start(query: String, fromPage: Int, forward: Boolean, onScan: (pageIndex: Int) -> Unit): PdfFindHit? {
        clear()
        this.query = query
        hit = scan(fromPage, forward, onScan)
        return hit
    }

    /** Moves to the neighbouring match, on this page or on the next page that has one. */
    suspend fun step(forward: Boolean, onScan: (pageIndex: Int) -> Unit): PdfFindHit? {
        val current = hit ?: return null
        val neighbour = current.matchIndex + direction(forward)
        hit = if (neighbour in 0 until current.matches.count) {
            current.copy(matchIndex = neighbour)
        } else {
            scan(current.pageIndex + direction(forward), forward, onScan) ?: current
        }
        return hit
    }

    fun clear() {
        hit = null
        query = ""
    }

    private suspend fun scan(fromPage: Int, forward: Boolean, onScan: (pageIndex: Int) -> Unit): PdfFindHit? {
        val total = pageCount()
        var offset = 0
        var found: PdfFindHit? = null
        while (found == null && offset < total) {
            // Cached pages answer without suspending, so a long document must give the caller's thread back.
            yield()
            val page = (fromPage + offset * direction(forward)).mod(total)
            if (offset > 0) onScan(page)
            val matches = readPage(page, query)
            if (matches.count > 0) found = PdfFindHit(page, if (forward) 0 else matches.count - 1, matches)
            offset++
        }
        return found
    }

    private fun direction(forward: Boolean): Int = if (forward) 1 else -1
}

/**
 * Ranges of [query] in [text], case-insensitive. A whitespace run in the query matches any whitespace run,
 * so a phrase broken across recognised lines or native text runs still matches.
 */
internal fun findPdfTextRanges(text: String, query: String): List<IntRange> {
    val parts = query.split(WHITESPACE_RUN).filter { it.isNotEmpty() }
    if (parts.isEmpty()) return emptyList()
    val pattern = parts.joinToString(WHITESPACE_PATTERN) { Regex.escape(it) }
    return Regex(pattern, RegexOption.IGNORE_CASE).findAll(text).map { it.range }.toList()
}

/**
 * Boxes of each match in [ranges], cut out of the [words] it touches. A partly matched word is sliced by
 * character position, which is approximate for a proportional font.
 */
internal fun pdfMatchBoxes(ranges: List<IntRange>, words: List<PdfWord>): List<List<PdfMarkBox>> =
    ranges.map { range -> words.mapNotNull { word -> word.sliceFor(range) } }

private fun PdfWord.sliceFor(range: IntRange): PdfMarkBox? {
    val from = maxOf(start, range.first)
    val to = minOf(end, range.last + 1)
    if (from >= to) return null
    val perChar = (box.right - box.left) / (end - start)
    return box.copy(left = box.left + perChar * (from - start), right = box.left + perChar * (to - start))
}

private const val WHITESPACE_PATTERN = "\\s+"
private val WHITESPACE_RUN = Regex(WHITESPACE_PATTERN)
