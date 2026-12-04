package com.sza.fastmediasorter.ui.player.helpers

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import androidx.annotation.RequiresApi
import com.sza.fastmediasorter.core.util.errorUnlessCancellation
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber

/**
 * Thread-safe wrapper around PdfRenderer using Kotlin Mutex.
 * Ensures only one page is open/rendered at a time, preventing concurrent access crashes.
 *
 * PdfRenderer is NOT thread-safe - only one Page can be open at any moment.
 */
class PdfRendererWrapper(
    private val renderer: PdfRenderer
) {
    private val mutex = Mutex()
    @Volatile
    var isClosed = false
        private set
    val pageCount: Int = renderer.pageCount // Cached at creation to avoid access after close

    /**
     * Render a specific page to a Bitmap.
     * Thread-safe: blocks concurrent access via Mutex.
     *
     * @param pageIndex Page number (0-based)
     * @param width Target bitmap width
     * @param maxDimension Maximum dimension cap
     * @return Rendered Bitmap, or null on error
     */
    suspend fun renderPage(pageIndex: Int, width: Int, maxDimension: Int = MAX_DIMENSION): Bitmap? {
        if (pageIndex < 0 || pageIndex >= pageCount || isClosed) return null

        return mutex.withLock {
            if (isClosed) return@withLock null
            try {
                val page = renderer.openPage(pageIndex)
                try {
                    val aspectRatio = page.height.toFloat() / page.width.toFloat()
                    var bmpWidth = width.coerceAtMost(maxDimension)
                    var bmpHeight = (bmpWidth * aspectRatio).toInt().coerceAtMost(maxDimension)

                    // If height exceeds max, scale down width proportionally
                    if (bmpHeight >= maxDimension) {
                        bmpHeight = maxDimension
                        bmpWidth = (bmpHeight / aspectRatio).toInt()
                    }

                    val bitmap = Bitmap.createBitmap(bmpWidth, bmpHeight, Bitmap.Config.ARGB_8888)
                    bitmap.eraseColor(Color.WHITE)
                    page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    bitmap
                } finally {
                    page.close()
                }
            } catch (e: Exception) {
                e.errorUnlessCancellation("PdfRendererWrapper: Error rendering page $pageIndex")
                null
            }
        }
    }

    /** Native text layer of a page, runs joined by spaces; blank for a scanned page or on a read error. */
    @RequiresApi(PdfNativeTextLayout.API_NATIVE_PDF_TEXT)
    suspend fun extractNativeText(pageIndex: Int): String {
        if (pageIndex < 0 || pageIndex >= pageCount || isClosed) return ""
        return mutex.withLock {
            if (isClosed) return@withLock ""
            try {
                val page = renderer.openPage(pageIndex)
                try {
                    @Suppress("NewApi")
                    page.getTextContents().joinToString(" ") { it.text }
                } finally {
                    page.close()
                }
            } catch (e: Exception) {
                e.errorUnlessCancellation("PdfRendererWrapper: Error reading text of page $pageIndex")
                ""
            }
        }
    }

    /** Boxes of every match of [query] on a page with a text layer, as page fractions. */
    @RequiresApi(PdfNativeTextLayout.API_NATIVE_PDF_TEXT)
    internal suspend fun findNativeMarks(pageIndex: Int, query: String): List<List<PdfMarkBox>> {
        if (pageIndex < 0 || pageIndex >= pageCount || isClosed) return emptyList()
        return mutex.withLock {
            if (isClosed) return@withLock emptyList()
            try {
                val page = renderer.openPage(pageIndex)
                try {
                    readMarks(page, query.trim())
                } finally {
                    page.close()
                }
            } catch (e: Exception) {
                e.errorUnlessCancellation("PdfRendererWrapper: Error searching page $pageIndex")
                emptyList()
            }
        }
    }

    // The platform search gives exact boxes. When it finds fewer matches than the app's own matching does
    // (a phrase broken across lines), the word boxes of the text layer stand in.
    @RequiresApi(PdfNativeTextLayout.API_NATIVE_PDF_TEXT)
    @Suppress("NewApi")
    private fun readMarks(page: PdfRenderer.Page, query: String): List<List<PdfMarkBox>> {
        val width = page.width
        val height = page.height
        val exact = page.searchText(query).map { match -> match.bounds.map { it.toMarkBox(width, height) } }
        val layout = PdfNativeTextLayout.from(page.getTextContents(), width, height, width, height)
        val words = layout.items.flatMap { item ->
            item.boxes.map { PdfWord(item.range.first, item.range.last + 1, it.toMarkBox(width, height)) }
        }
        val fromWords = pdfMatchBoxes(findPdfTextRanges(layout.text, query), words)
        return if (exact.size >= fromWords.size) exact else fromWords
    }

    /**
     * Get page dimensions (width x height in points) without rendering.
     */
    suspend fun getPageDimensions(pageIndex: Int): Pair<Int, Int>? {
        if (pageIndex < 0 || pageIndex >= pageCount || isClosed) return null
        return mutex.withLock {
            if (isClosed) return@withLock null
            try {
                val page = renderer.openPage(pageIndex)
                try {
                    page.width to page.height
                } finally {
                    page.close()
                }
            } catch (e: Exception) {
                e.errorUnlessCancellation("PdfRendererWrapper: Error getting dimensions for page $pageIndex")
                null
            }
        }
    }

    /**
     * Close the PdfRenderer behind any in-flight render. Waits on the same [mutex] the render
     * paths hold, so a render that already passed its isClosed check finishes before the
     * renderer goes away; one that has not acquired the lock yet sees [isClosed] inside it and
     * returns null instead of touching the closed renderer.
     */
    suspend fun closeLocked() {
        mutex.withLock {
            isClosed = true
            try {
                renderer.close()
                Timber.d("PdfRendererWrapper: Closed")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "PdfRendererWrapper: Error closing renderer")
            }
        }
    }

    companion object {
        const val MAX_DIMENSION = 2560
    }
}
