package com.sza.fastmediasorter.ui.player.helpers

import android.view.View
import android.view.ViewGroup
import androidx.core.view.descendants
import com.sza.fastmediasorter.R

/**
 * A rotation re-inflates the player layout, where every document view starts `gone`. The viewers only
 * redraw content, so which of their views were on screen has to be carried from the outgoing tree,
 * otherwise the open document stays invisible.
 */
internal object ReaderViewStateCarrier {

    private val DOCUMENT_VIEW_IDS = intArrayOf(
        R.id.photoDualSurfaceContainer,
        R.id.photoView,
        R.id.pdfScrollRecyclerView,
        R.id.pdfControlsLayout,
        R.id.btnPdfPrevPage,
        R.id.btnPdfNextPage,
        R.id.tvPdfPageIndicator,
        R.id.epubWebView,
        R.id.epubControlsLayout,
        R.id.btnEpubPrevChapter,
        R.id.btnEpubNextChapter,
        R.id.officeDocumentViewerContainer,
    )

    fun carry(outgoingRoot: View, freshRoot: View) {
        val outgoing = documentViews(outgoingRoot)
        val fresh = documentViews(freshRoot)
        carryVisibility(
            ids = DOCUMENT_VIEW_IDS,
            read = { id -> outgoing[id]?.visibility },
            write = { id, visibility -> fresh[id]?.visibility = visibility },
        )
    }

    private fun documentViews(root: View): Map<Int, View> =
        (root as? ViewGroup)?.descendants.orEmpty().filter { it.id in DOCUMENT_VIEW_IDS }.associateBy { it.id }

    /** A view the outgoing tree did not have keeps the value its own layout declares. */
    fun carryVisibility(ids: IntArray, read: (Int) -> Int?, write: (Int, Int) -> Unit) {
        ids.forEach { id -> read(id)?.let { write(id, it) } }
    }
}
