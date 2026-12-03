package com.sza.fastmediasorter.domain.text

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.regex.Pattern

/** One match, relative to the page it starts on; [end] may reach past [pageLength] into the next page. */
data class TextMatch(val page: Int, val start: Int, val end: Int, val pageLength: Int) {
    /** The part of the match lying on [shownPage], in that page's offsets; null when none of it does. */
    fun rangeOn(shownPage: Int): IntRange? = when {
        shownPage == page -> start until minOf(end, pageLength)
        shownPage == page + 1 && end > pageLength -> 0 until end - pageLength
        else -> null
    }
}

/** @property truncated more matches exist than the list holds. */
data class PagedTextMatches(val matches: List<TextMatch>, val truncated: Boolean)

/**
 * Searches a paged text as one document. Each page is matched inside a window holding a little of the
 * previous page (for look-behind and the word guard) and the whole next page, so a match cut by a page
 * boundary is found once. A match reaching further than the next page is out of bounds.
 */
object PagedTextSearch {
    const val MAX_MATCHES = 10_000
    private const val CONTEXT_CHARS = 64

    private data class Window(val page: Int, val text: String, val base: Int, val pageLength: Int)

    /** @property overlap characters of the next page already taken by the last match. */
    private data class Scan(val overlap: Int, val truncated: Boolean)

    /** @param readPage returns null past the last page. */
    suspend fun find(
        pattern: Pattern,
        maxMatches: Int = MAX_MATCHES,
        readPage: (Int) -> String?,
    ): PagedTextMatches {
        val found = ArrayList<TextMatch>()
        var context = ""
        var current = readPage(0)
        var index = 0
        var scan = Scan(overlap = 0, truncated = false)
        while (current != null && !scan.truncated) {
            currentCoroutineContext().ensureActive()
            val next = readPage(index + 1)
            val window = Window(index, context + current + next.orEmpty(), context.length, current.length)
            scan = scan(pattern, window, scan.overlap, maxMatches, found)
            context = current.takeLast(CONTEXT_CHARS)
            current = next
            index++
        }
        return PagedTextMatches(found, scan.truncated)
    }

    private fun scan(
        pattern: Pattern,
        window: Window,
        skip: Int,
        maxMatches: Int,
        into: MutableList<TextMatch>,
    ): Scan {
        val limit = window.base + window.pageLength
        val matcher = pattern.matcher(window.text)
        var hasMatch = matcher.find((window.base + skip).coerceAtMost(window.text.length))
        var overlap = 0
        var truncated = false
        while (hasMatch && matcher.start() < limit) {
            val isEmptyMatch = matcher.end() == matcher.start()
            truncated = !isEmptyMatch && into.size >= maxMatches
            if (!isEmptyMatch && !truncated) {
                val start = matcher.start() - window.base
                into.add(TextMatch(window.page, start, matcher.end() - window.base, window.pageLength))
                overlap = (matcher.end() - limit).coerceAtLeast(0)
            }
            hasMatch = !truncated && matcher.find()
        }
        return Scan(overlap, truncated)
    }
}
