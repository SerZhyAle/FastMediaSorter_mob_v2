package com.sza.fastmediasorter.ui.player.standalone.helpers

import android.view.Menu
import android.view.inputmethod.InputMethodManager
import androidx.activity.ComponentActivity
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.ui.common.popupIconColor
import com.sza.fastmediasorter.ui.player.helpers.EpubViewerManager
import com.sza.fastmediasorter.ui.player.helpers.PdfViewerManager
import com.sza.fastmediasorter.ui.player.helpers.PlayerBindingSafeViews
import com.sza.fastmediasorter.ui.player.helpers.SearchControlsManager

/** PDF find and the PDF overflow entries of the standalone document host. */
internal class DocumentStandaloneSearchManager(
    private val activity: ComponentActivity,
    private val safeViews: PlayerBindingSafeViews,
    private val pdfViewer: () -> PdfViewerManager,
    private val epubViewer: () -> EpubViewerManager,
    currentFile: () -> MediaFile?,
) {
    private val searchControls = SearchControlsManager(
        safeViews = safeViews,
        // This host renders no plain text.
        textViewerManagerProvider = { null },
        pdfViewerManagerProvider = pdfViewer,
        epubViewerManagerProvider = epubViewer,
        lifecycleScope = activity.lifecycleScope,
        inputMethodManager = activity.getSystemService(InputMethodManager::class.java),
        callback = object : SearchControlsManager.SearchControlsCallback {
            override fun getCurrentMediaFile(): MediaFile? = currentFile()
            override fun scheduleHideControls() = Unit
            override fun onEpubTranslate() {
                epubViewer().toggleTranslation()
            }
            override fun showTranslationSettingsDialog() = Unit
        },
    )

    fun setup() {
        searchControls.setupSearchPanel()
        safeViews.btnSearchPdfCmd.setOnClickListener { searchControls.showSearchPanel() }
    }

    /** The keyboard "find in document" command; EPUB keeps its own cross-chapter search. */
    fun openDocumentSearch(type: MediaType?) {
        when (type) {
            MediaType.PDF -> searchControls.showSearchPanel()
            MediaType.EPUB -> epubViewer().showCrossChapterSearch()
            else -> Unit
        }
    }

    /** True when an open search panel consumed the dismissal. */
    fun closeIfOpen(): Boolean {
        val open = safeViews.searchPanel.isVisible
        if (open) searchControls.hideSearchPanel()
        return open
    }

    /** The command buttons are landscape-only, so the overflow menu carries both PDF entries always. */
    fun addPdfMenuItems(menu: Menu) {
        addItem(menu, R.id.menu_search, R.string.search_in_pdf, R.drawable.ic_search)
        addItem(menu, R.id.menu_pdf_thumbnails, R.string.pdf_thumbnails, R.drawable.ic_view_list)
    }

    fun handleMenu(itemId: Int): Boolean {
        when (itemId) {
            R.id.menu_search -> searchControls.showSearchPanel()
            R.id.menu_pdf_thumbnails -> pdfViewer().showThumbnailNavigation()
        }
        return itemId == R.id.menu_search || itemId == R.id.menu_pdf_thumbnails
    }

    private fun addItem(menu: Menu, id: Int, @StringRes title: Int, @DrawableRes icon: Int) {
        val item = menu.add(Menu.NONE, id, Menu.NONE, title).setIcon(icon)
        // Items added after the inflated ones were tinted need their own tint.
        item.icon?.mutate()?.setTint(activity.popupIconColor())
    }
}
