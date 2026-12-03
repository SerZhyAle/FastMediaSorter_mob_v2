package com.sza.fastmediasorter.ui.player.helpers

import android.view.Menu
import android.view.View
import android.view.inputmethod.InputMethodManager
import androidx.annotation.StringRes
import androidx.appcompat.widget.PopupMenu
import androidx.core.view.isVisible
import androidx.lifecycle.LifecycleCoroutineScope
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.text.TextSearchOptions
import com.sza.fastmediasorter.ui.common.showSoftInputImplicitly
import com.sza.fastmediasorter.utils.UserActionLogger
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Manages search controls setup and search operations for the player hosts.
 *
 * Responsibilities:
 * - Setup search button listeners (PDF/Text/EPUB)
 * - Show/hide search panel with keyboard management
 * - Perform search across different media types
 * - Navigate search results (next/previous match)
 * - Update search counter display
 * - Clear search state
 *
 * Supports search for:
 * - PDF files (via PdfViewerManager)
 * - Text files (via TextViewerManager)
 * - EPUB files (via EpubViewerManager)
 */
@android.annotation.SuppressLint("SetTextI18n")
class SearchControlsManager(
    // Root-based view seam, so a trimmed standalone layout can host the panel too.
    private val safeViews: PlayerBindingSafeViews,
    private val textViewerManagerProvider: () -> TextViewerManager?,
    // Null on a host that renders neither format.
    private val pdfViewerManagerProvider: (() -> PdfViewerManager)?,
    private val epubViewerManagerProvider: (() -> EpubViewerManager)?,
    private val lifecycleScope: LifecycleCoroutineScope,
    private val inputMethodManager: InputMethodManager,
    private val callback: SearchControlsCallback
) {
    private var searchJob: Job? = null

    // Lives as long as the screen: a way of reading this query, not a setting.
    private var textOptions = TextSearchOptions()

    interface SearchControlsCallback {
        fun getCurrentMediaFile(): com.sza.fastmediasorter.domain.model.MediaFile?
        fun scheduleHideControls()
        fun onEpubTranslate()
        fun showTranslationSettingsDialog()
    }

    /**
     * Setup all search control listeners.
     * Called once during PlayerActivity initialization.
     */
    fun setupSearchControls() {
        setupCommandButtons()
        setupSearchPanel()
    }

    private fun setupCommandButtons() {
        // Search button click listeners (in command panel)
        safeViews.btnSearchPdfCmd.setOnClickListener {
            UserActionLogger.logButtonClick("SearchPdfCmd", "SearchControlsManager")
            showSearchPanel()
            callback.scheduleHideControls()
        }

        safeViews.btnSearchTextCmd.setOnClickListener {
            UserActionLogger.logButtonClick("SearchTextCmd", "SearchControlsManager")
            showSearchPanel()
            callback.scheduleHideControls()
        }

        // EPUB search in command panel
        safeViews.btnSearchEpubCmd.setOnClickListener {
            UserActionLogger.logButtonClick("SearchEpubCmd", "SearchControlsManager")
            showSearchPanel()
            callback.scheduleHideControls()
        }

        // EPUB translate in command panel
        safeViews.btnTranslateEpubCmd.setOnClickListener {
            UserActionLogger.logButtonClick("TranslateEpubCmd", "SearchControlsManager")
            callback.onEpubTranslate()
            callback.scheduleHideControls()
        }
        safeViews.btnTranslateEpubCmd.setOnLongClickListener {
            Timber.d("SearchControlsManager: EPUB translate button LONG-CLICKED - showing settings dialog")
            try {
                callback.showTranslationSettingsDialog()
                Timber.d("SearchControlsManager: showTranslationSettingsDialog() called successfully")
            } catch (e: Exception) {
                Timber.e(e, "SearchControlsManager: Error calling showTranslationSettingsDialog()")
            }
            true
        }
    }

    /** Wires the search panel alone, for a host that owns its command buttons itself. */
    fun setupSearchPanel() {
        safeViews.btnCloseSearch.setOnClickListener {
            UserActionLogger.logButtonClick("CloseSearch", "SearchControlsManager")
            hideSearchPanel()
        }

        safeViews.btnSearchNext.setOnClickListener {
            UserActionLogger.logButtonClick("SearchNext", "SearchControlsManager")
            performSearchNavigation(forward = true)
        }

        safeViews.btnSearchPrev.setOnClickListener {
            UserActionLogger.logButtonClick("SearchPrev", "SearchControlsManager")
            performSearchNavigation(forward = false)
        }

        safeViews.btnSearchOptions.setOnClickListener {
            UserActionLogger.logButtonClick("SearchOptions", "SearchControlsManager")
            showTextSearchOptions(it)
        }

        // Search query input
        safeViews.etSearchQuery.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH) {
                performSearch()
                true
            } else {
                false
            }
        }

        safeViews.etSearchQuery.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                if (s.isNullOrBlank()) {
                    clearSearch()
                } else {
                    performSearch()
                }
            }
        })
    }

    /**
     * Show search panel with keyboard.
     * Displays search input field and focuses it.
     */
    fun showSearchPanel() {
        updateOptionsButton()
        safeViews.searchPanel.isVisible = true
        safeViews.etSearchQuery.requestFocus()
        inputMethodManager.showSoftInputImplicitly(safeViews.etSearchQuery)
    }

    /**
     * Hide search panel with keyboard.
     * Clears search query and hides search results.
     */
    fun hideSearchPanel() {
        safeViews.searchPanel.isVisible = false
        safeViews.etSearchQuery.text.clear()
        clearSearch()
        inputMethodManager.hideSoftInputFromWindow(safeViews.etSearchQuery.windowToken, 0)
    }

    /** True when an open search panel consumed the dismissal. */
    fun closeIfOpen(): Boolean {
        val isOpen = safeViews.searchPanel.isVisible
        if (isOpen) hideSearchPanel()
        return isOpen
    }

    private fun updateOptionsButton() {
        safeViews.btnSearchOptions.isVisible = callback.getCurrentMediaFile()?.type == MediaType.TEXT
    }

    private fun showTextSearchOptions(anchor: View) {
        val popup = PopupMenu(anchor.context, anchor)
        addOption(popup.menu, OPTION_REGEX, R.string.search_option_regex, textOptions.regex)
        addOption(popup.menu, OPTION_WHOLE_WORD, R.string.search_option_whole_word, textOptions.wholeWord)
        popup.setOnMenuItemClickListener { item ->
            textOptions = if (item.itemId == OPTION_REGEX) {
                textOptions.copy(regex = !textOptions.regex)
            } else {
                textOptions.copy(wholeWord = !textOptions.wholeWord)
            }
            performSearch()
            true
        }
        popup.show()
    }

    private fun addOption(menu: Menu, id: Int, @StringRes title: Int, checked: Boolean) {
        val item = menu.add(Menu.NONE, id, Menu.NONE, title)
        item.isCheckable = true
        item.isChecked = checked
    }

    /**
     * Perform search in current media file.
     * Searches in PDF/Text/EPUB and updates counter.
     */
    private fun performSearch() {
        // A search still reading the previous query must not overwrite this one's counter.
        searchJob?.cancel()
        updateOptionsButton()
        val query = safeViews.etSearchQuery.text.toString()
        val currentFile = callback.getCurrentMediaFile()
        if (query.isBlank() || currentFile == null) {
            safeViews.tvSearchCounter.isVisible = false
            return
        }

        searchJob = lifecycleScope.launch {
            if (currentFile.type == MediaType.TEXT) {
                searchTextFile(query)
            } else {
                searchDocument(currentFile.type, query)
            }
        }
    }

    private suspend fun searchTextFile(query: String) {
        val viewer = textViewerManagerProvider() ?: return
        showPendingCounter()
        showTextStatus(viewer.searchText(query, textOptions))
    }

    private suspend fun searchDocument(type: MediaType, query: String) {
        if (type == MediaType.PDF) {
            searchPdf(query)
            return
        }
        val matchCount = when (type) {
            MediaType.EPUB -> {
                var count = 0
                epubViewerManagerProvider?.invoke()?.searchInEpub(query) { count = it }
                count
            }
            else -> 0
        }

        safeViews.tvSearchCounter.text = if (matchCount > 0) "1/$matchCount" else "0/0"
        safeViews.tvSearchCounter.isVisible = matchCount > 0
    }

    private suspend fun searchPdf(query: String) {
        val find = pdfViewerManagerProvider?.invoke()?.findManager ?: return
        showPendingCounter()
        showPdfHit(find.search(query, ::showScannedPage))
    }

    // An empty result stays on screen: a hidden counter reads as a search that never ran.
    private fun showPdfHit(hit: PdfFindHit?) {
        safeViews.tvSearchCounter.text = if (hit == null) "0/0" else "${hit.matchIndex + 1}/${hit.matches.count}"
        safeViews.tvSearchCounter.isVisible = true
    }

    private fun showScannedPage(pageIndex: Int) {
        val counter = safeViews.tvSearchCounter
        counter.text = counter.context.getString(R.string.pdf_search_scanning_page, pageIndex + 1)
    }

    /** Reading a scanned page or a long file takes a moment; the previous count would read as this query's. */
    private fun showPendingCounter() {
        safeViews.tvSearchCounter.text = ".."
        safeViews.tvSearchCounter.isVisible = true
    }

    private fun showTextStatus(status: TextSearchStatus) {
        val counter = safeViews.tvSearchCounter
        val cutMark = if (status.truncated) "+" else ""
        counter.text = if (status.invalidPattern) {
            counter.context.getString(R.string.search_option_invalid_regex)
        } else {
            "${status.current}/${status.total}$cutMark"
        }
        counter.isVisible = true
    }

    /**
     * Navigate to next/previous search match.
     *
     * @param forward true for next match, false for previous
     */
    private fun performSearchNavigation(forward: Boolean) {
        val currentFile = callback.getCurrentMediaFile() ?: return

        when (currentFile.type) {
            MediaType.TEXT -> navigateTextResults(forward)
            MediaType.PDF -> navigatePdfResults(forward)
            MediaType.EPUB -> navigateEpubResults(forward)
            else -> {}
        }
    }

    private fun navigateTextResults(forward: Boolean) {
        val viewer = textViewerManagerProvider() ?: return
        if (safeViews.etSearchQuery.text.isBlank()) return
        searchJob?.cancel()
        searchJob = lifecycleScope.launch { showTextStatus(viewer.stepSearch(forward)) }
    }

    private fun navigateEpubResults(forward: Boolean) {
        val epubViewer = epubViewerManagerProvider?.invoke() ?: return
        if (forward) {
            epubViewer.nextSearchMatch()
        } else {
            epubViewer.previousSearchMatch()
        }
    }

    private fun navigatePdfResults(forward: Boolean) {
        val find = pdfViewerManagerProvider?.invoke()?.findManager ?: return
        val query = safeViews.etSearchQuery.text.toString()
        // A running search is already on its way to a match; a second press would restart it.
        if (query.isBlank() || searchJob?.isActive == true) return
        searchJob = lifecycleScope.launch {
            showPendingCounter()
            showPdfHit(find.step(forward, query, ::showScannedPage))
        }
    }

    /**
     * Clear search state for current media file.
     * Removes highlights and hides counter.
     */
    fun clearSearch() {
        searchJob?.cancel()
        val currentFile = callback.getCurrentMediaFile() ?: return

        when (currentFile.type) {
            MediaType.TEXT -> {
                textViewerManagerProvider()?.clearSearch()
            }
            MediaType.EPUB -> {
                epubViewerManagerProvider?.invoke()?.clearSearch()
            }
            MediaType.PDF -> {
                pdfViewerManagerProvider?.invoke()?.findManager?.clear()
            }
            else -> {}
        }

        safeViews.tvSearchCounter.isVisible = false
    }

    private companion object {
        const val OPTION_REGEX = 1
        const val OPTION_WHOLE_WORD = 2
    }
}
