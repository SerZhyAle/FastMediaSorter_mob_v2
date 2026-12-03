package com.sza.fastmediasorter.ui.player.helpers

import android.text.Spannable
import android.text.SpannableString
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.text.LineNumberedText
import com.sza.fastmediasorter.domain.text.PagedTextMatches
import com.sza.fastmediasorter.domain.text.PagedTextSearch
import com.sza.fastmediasorter.domain.text.TextMatch
import com.sza.fastmediasorter.domain.text.TextSearchOptions
import com.sza.fastmediasorter.domain.text.TextSearchPattern
import com.sza.fastmediasorter.utils.UserActionLogger
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.IOException
import java.util.regex.Pattern

/** What the search panel shows: [current] is 1-based and 0 when nothing matched. */
data class TextSearchStatus(
    val current: Int = 0,
    val total: Int = 0,
    val truncated: Boolean = false,
    val invalidPattern: Boolean = false,
)

/**
 * Text search as a session over the whole paged file: holds the matches and the current one, brings its
 * page on screen and paints the matches of whatever page is rendered. Also the viewer's scroll jumps.
 */
internal class TextViewerSearchManager(
    private val safeViews: PlayerBindingSafeViews,
    private val ioDispatcher: CoroutineDispatcher,
    private val host: Host,
) {
    interface Host {
        fun pager(): TextFilePager?

        /** True when the file is shown as rendered Markdown while no search holds matches. */
        fun rendersMarkdown(): Boolean

        suspend fun showPage(pager: TextFilePager, page: Int)

        fun rerenderPage()
    }

    private data class Request(val query: String, val options: TextSearchOptions)

    private class Results(
        val pager: TextFilePager,
        val revision: Int,
        val found: PagedTextMatches,
        var index: Int,
    ) {
        val current: TextMatch get() = found.matches[index]

        fun status() = TextSearchStatus(index + 1, found.matches.size, found.truncated)
    }

    /** The page now in the text view, as source text; offsets taken from another revision do not fit it. */
    private class RenderedPage(
        val pager: TextFilePager,
        val revision: Int,
        val page: Int,
        val numbers: LineNumberedText?,
    )

    private class MatchMark(color: Int) : BackgroundColorSpan(color)

    private class MatchTextMark(color: Int) : ForegroundColorSpan(color)

    private var request: Request? = null
    private var results: Results? = null
    private var rendered: RenderedPage? = null
    private var isViewMarked = false
    private var isScrollPending = false

    /** While true, a Markdown page has to be rendered as source: match offsets are source offsets. */
    val hasMatches: Boolean get() = results?.let(::isLive) == true

    suspend fun search(query: String, options: TextSearchOptions): TextSearchStatus {
        if (query.isBlank()) {
            clear()
            return TextSearchStatus()
        }
        request = Request(query, options)
        results = null
        val pattern = TextSearchPattern.compile(query, options)
        val pager = host.pager()
        val found = if (pattern == null || pager == null) null else findIn(pager, pattern)
        if (found == null) {
            restoreView()
        } else {
            results = found
            reveal(found)
        }
        return found?.status() ?: TextSearchStatus(invalidPattern = pattern == null)
    }

    /** Move to the next or previous match; a dropped result list is searched again first. */
    suspend fun step(forward: Boolean): TextSearchStatus {
        val pending = request ?: return TextSearchStatus()
        val live = results?.takeIf(::isLive)
        return if (live == null) {
            search(pending.query, pending.options)
        } else {
            val size = live.found.matches.size
            live.index = (live.index + if (forward) 1 else size - 1) % size
            reveal(live)
            live.status()
        }
    }

    fun clear() {
        request = null
        results = null
        isScrollPending = false
        restoreView()
    }

    /** The file or its pager changed: the matches are stale, the typed query is kept for the next step. */
    fun invalidate() {
        results = null
        rendered = null
        isViewMarked = false
        isScrollPending = false
    }

    /** The text view is about to be filled with something else. */
    fun onPageReplaced() {
        rendered = null
        isViewMarked = false
    }

    /** [page] is in the text view as source text; also called again when late syntax colours replace it. */
    fun onSourceRendered(page: Int, numbers: LineNumberedText?) {
        rendered = host.pager()?.let { RenderedPage(it, it.revision, page, numbers) }
        paint()
    }

    private suspend fun findIn(pager: TextFilePager, pattern: Pattern): Results? {
        val revision = pager.revision
        val found = try {
            withContext(ioDispatcher) { PagedTextSearch.find(pattern) { pager.peekPage(it) } }
        } catch (e: IOException) {
            Timber.w(e, "Text search could not read the file")
            null
        }
        // The file may have been closed or rewritten while its pages were read.
        val isStale = host.pager() !== pager || pager.revision != revision
        if (found == null || found.matches.isEmpty() || isStale) return null
        val first = found.matches.indexOfFirst { it.page >= pager.currentPage }
        return Results(pager, revision, found, first.coerceAtLeast(0))
    }

    private fun isLive(candidate: Results): Boolean =
        candidate.pager === host.pager() && candidate.revision == candidate.pager.revision

    private suspend fun reveal(shown: Results) {
        isScrollPending = true
        val view = rendered
        val isOnScreen = view != null && view.pager === shown.pager &&
            view.revision == shown.revision && view.page == shown.current.page
        if (isOnScreen) paint() else host.showPage(shown.pager, shown.current.page)
    }

    private fun paint() {
        val shown = results?.takeIf(::isLive) ?: return
        val view = rendered?.takeIf { it.pager === shown.pager && it.revision == shown.revision } ?: return
        val textView = safeViews.tvTextContent
        val text = SpannableString(textView.text)
        removeMarks(text)
        var currentStart: Int? = null
        shown.found.matches.forEachIndexed { index, match ->
            val source = match.rangeOn(view.page) ?: return@forEachIndexed
            val from = (view.numbers?.displayedOffset(source.first) ?: source.first).coerceIn(0, text.length)
            val last = view.numbers?.displayedOffset(source.last) ?: source.last
            val to = (last + 1).coerceIn(from, text.length)
            if (to == from) return@forEachIndexed
            val isCurrent = index == shown.index
            mark(text, from, to, isCurrent)
            if (isCurrent && view.page == match.page) currentStart = from
        }
        textView.setText(text, TextView.BufferType.SPANNABLE)
        isViewMarked = true
        currentStart?.takeIf { isScrollPending }?.let {
            isScrollPending = false
            scrollToOffset(it)
        }
    }

    private fun mark(text: Spannable, from: Int, to: Int, isCurrent: Boolean) {
        val context = safeViews.tvTextContent.context
        val background =
            if (isCurrent) R.color.text_find_current_match_background else R.color.text_find_match_background
        text.setSpan(MatchMark(ContextCompat.getColor(context, background)), from, to, MARK_FLAGS)
        if (isCurrent) {
            val foreground = ContextCompat.getColor(context, R.color.text_find_current_match_text)
            text.setSpan(MatchTextMark(foreground), from, to, MARK_FLAGS)
        }
    }

    private fun removeMarks(text: Spannable) {
        text.getSpans(0, text.length, MatchMark::class.java).forEach(text::removeSpan)
        text.getSpans(0, text.length, MatchTextMark::class.java).forEach(text::removeSpan)
    }

    private fun restoreView() {
        if (!isViewMarked) return
        isViewMarked = false
        if (host.rendersMarkdown()) {
            host.rerenderPage()
        } else {
            val text = SpannableString(safeViews.tvTextContent.text)
            removeMarks(text)
            safeViews.tvTextContent.setText(text, TextView.BufferType.SPANNABLE)
        }
    }

    private fun scrollToOffset(offset: Int) {
        val textView = safeViews.tvTextContent
        val scrollView = safeViews.textScrollView
        // The new text has no layout until the next pass.
        textView.post {
            val layout = textView.layout ?: return@post
            val line = layout.getLineForOffset(offset.coerceAtMost(textView.length()))
            val top = textView.top + textView.totalPaddingTop + layout.getLineTop(line)
            // Part of the way down keeps the match clear of both the search panel and the keyboard.
            scrollView.smoothScrollTo(0, (top - scrollView.height / SCROLL_ANCHOR_DIVISOR).coerceAtLeast(0))
        }
    }

    fun scrollToTop() {
        safeViews.textScrollView.post {
            safeViews.textScrollView.fullScroll(android.view.View.FOCUS_UP)
        }
        UserActionLogger.logNavigation("Top", "TextViewerManager")
    }

    fun scrollToBottom() {
        safeViews.textScrollView.post {
            safeViews.textScrollView.fullScroll(android.view.View.FOCUS_DOWN)
        }
        UserActionLogger.logNavigation("Bottom", "TextViewerManager")
    }

    private companion object {
        const val MARK_FLAGS = Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
        const val SCROLL_ANCHOR_DIVISOR = 3
    }
}
