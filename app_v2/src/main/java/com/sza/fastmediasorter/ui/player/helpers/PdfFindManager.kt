package com.sza.fastmediasorter.ui.player.helpers

import android.widget.ImageView
import androidx.recyclerview.widget.LinearLayoutManager
import com.sza.fastmediasorter.core.cache.TranslationCacheManager
import kotlinx.coroutines.CancellationException
import timber.log.Timber

/** What [PdfFindManager] needs from the viewer that holds the document. */
internal interface PdfFindHost {
    val pageCount: Int
    val documentPath: String?
    val isScrollMode: Boolean

    /** The page asked for last; in page mode a render still in flight has not reached it yet. */
    val requestedPage: Int

    /** The page on screen. */
    val renderedPage: Int

    fun turnToPage(pageIndex: Int)
    fun scrollToPage(pageIndex: Int)
    suspend fun nativeMarks(pageIndex: Int, query: String): List<List<PdfMarkBox>>
    fun reportTextlessDocument()
}

/**
 * Find in the open PDF: which match is held, which page that puts on screen and where it is drawn.
 *
 * Main-thread confined.
 */
internal class PdfFindManager(
    private val safeViews: PlayerBindingSafeViews,
    private val textSource: PdfPageTextSource,
    private val host: PdfFindHost,
) : PdfPageAdapter.PageViewListener {
    private val find = PdfDocumentFind(pageCount = { host.pageCount }, readPage = ::readPage)
    private val highlighter = PdfMatchHighlighter()

    // Typing on keeps searching from where the query began, not from the page an earlier prefix jumped to.
    private var anchorPage: Int? = null

    // The page find last put or found on screen; any other page means the reader moved on.
    private var boundPage: Int? = null
    private var revealPending = false
    private var document = 0
    private var searchedDocument = 0
    private var recognitionDown = false
    private var sawText = false
    private var textlessReported = false

    /** Finds [query] from the page the query was started on; null when the document has no match. */
    suspend fun search(query: String, onScan: (pageIndex: Int) -> Unit): PdfFindHit? {
        val anchor = anchorPage?.takeUnless { hasReaderMoved() } ?: host.requestedPage
        return startFrom(anchor, forward = true, query = query, onScan = onScan)
    }

    /** Moves to the next or previous match; after a manual page turn it searches from the page on screen. */
    suspend fun step(forward: Boolean, query: String, onScan: (pageIndex: Int) -> Unit): PdfFindHit? {
        if (find.hit == null || find.query != query || hasReaderMoved()) {
            return startFrom(host.requestedPage, forward, query, onScan)
        }
        beginPass()
        return find.step(forward, onScan).also { show(it) }
    }

    /** Forgets the query and removes the highlight. */
    fun clear() {
        find.clear()
        highlighter.clear()
        anchorPage = null
        boundPage = null
        revealPending = false
    }

    fun onDocumentChanged() {
        document++
        textlessReported = false
        textSource.clear()
        clear()
    }

    /** The views that carried the highlight are going away or being repurposed. */
    fun onViewsReplaced() {
        highlighter.clear()
        revealPending = false
    }

    /** Page mode finished putting [pageIndex] on screen. */
    fun onPageRendered(pageIndex: Int) {
        val hit = find.hit
        if (hit?.pageIndex == pageIndex) drawOnPageView(hit) else highlighter.clear()
    }

    override fun onPageViewShown(view: ImageView, pageIndex: Int) {
        val hit = find.hit
        if (hit?.pageIndex == pageIndex) drawOnList(view, hit) else highlighter.detach(view)
    }

    override fun onPageViewRecycled(view: ImageView) = highlighter.detach(view)

    private suspend fun startFrom(
        pageIndex: Int,
        forward: Boolean,
        query: String,
        onScan: (pageIndex: Int) -> Unit,
    ): PdfFindHit? {
        anchorPage = pageIndex
        boundPage = pageIndex
        highlighter.clear()
        beginPass()
        val hit = find.start(query, pageIndex, forward, onScan)
        if (hit == null) reportIfTextless() else show(hit)
        return hit
    }

    private fun beginPass() {
        searchedDocument = document
        recognitionDown = false
        sawText = false
    }

    private suspend fun readPage(pageIndex: Int, query: String): PdfPageMatches {
        if (searchedDocument != document) throw CancellationException("PDF find: document changed")
        val content = textSource.contentOf(pageIndex, mayRecognize = !recognitionDown)
        // One refusal has already been explained; asking again for every page would repeat it.
        if (content == null) recognitionDown = true
        val text = content?.text.orEmpty()
        val ranges = findPdfTextRanges(text, query)
        if (text.isNotBlank()) sawText = true
        return if (content == null || ranges.isEmpty()) {
            translationMatches(pageIndex, query)
        } else {
            val marks = if (content.isNative) {
                host.nativeMarks(pageIndex, query)
            } else {
                pdfMatchBoxes(ranges, content.words)
            }
            PdfPageMatches(maxOf(ranges.size, marks.size), marks)
        }
    }

    // A word read off the translation overlay is still found; it has no box on the page itself.
    private fun translationMatches(pageIndex: Int, query: String): PdfPageMatches {
        val translation = TranslationCacheManager.getTranslation(host.documentPath.orEmpty(), pageIndex).orEmpty()
        if (translation.isNotBlank()) sawText = true
        return PdfPageMatches(findPdfTextRanges(translation, query).size)
    }

    // "0/0" alone does not say there was nothing to search.
    private fun reportIfTextless() {
        if (sawText || recognitionDown || textlessReported) return
        textlessReported = true
        host.reportTextlessDocument()
    }

    private fun hasReaderMoved(): Boolean {
        val bound = boundPage ?: return false
        return host.requestedPage != bound && !isListShowing(bound)
    }

    private fun isListShowing(pageIndex: Int): Boolean {
        val layout = safeViews.pdfScrollRecyclerView.layoutManager as? LinearLayoutManager
        return host.isScrollMode && layout != null &&
            pageIndex in layout.findFirstVisibleItemPosition()..layout.findLastVisibleItemPosition()
    }

    private fun show(hit: PdfFindHit?) {
        highlighter.clear()
        if (hit == null) return
        Timber.d("PDF find: match ${hit.matchIndex + 1}/${hit.matches.count} on page ${hit.pageIndex + 1}")
        boundPage = hit.pageIndex
        revealPending = true
        if (host.isScrollMode) showInList(hit) else showOnPage(hit)
    }

    private fun showOnPage(hit: PdfFindHit) {
        if (host.requestedPage != hit.pageIndex) {
            host.turnToPage(hit.pageIndex)
        } else if (host.renderedPage == hit.pageIndex) {
            drawOnPageView(hit)
        }
    }

    private fun showInList(hit: PdfFindHit) {
        val holder = safeViews.pdfScrollRecyclerView.findViewHolderForAdapterPosition(hit.pageIndex)
        val view = (holder as? PdfPageAdapter.PageViewHolder)?.imageView
        if (view?.drawable != null) drawOnList(view, hit) else host.scrollToPage(hit.pageIndex)
    }

    private fun drawOnPageView(hit: PdfFindHit) {
        highlighter.attach(safeViews.photoView, hit)
        if (revealPending) {
            revealPending = false
            highlighter.reveal(safeViews.photoView, hit)
        }
    }

    private fun drawOnList(view: ImageView, hit: PdfFindHit) {
        highlighter.attach(view, hit)
        if (revealPending) {
            revealPending = false
            highlighter.reveal(safeViews.pdfScrollRecyclerView, view, hit)
        }
    }
}
