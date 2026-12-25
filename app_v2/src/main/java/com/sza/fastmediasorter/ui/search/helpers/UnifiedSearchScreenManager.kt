package com.sza.fastmediasorter.ui.search.helpers

import android.text.Editable
import android.text.TextWatcher
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.ActivityUnifiedSearchBinding
import com.sza.fastmediasorter.domain.model.search.SkippedSearchSource
import com.sza.fastmediasorter.domain.model.search.SkippedSourceReason
import com.sza.fastmediasorter.domain.model.search.UnifiedSearchFilter
import com.sza.fastmediasorter.domain.model.search.UnifiedSearchQuickFilter
import com.sza.fastmediasorter.ui.common.help.HelpOpenManager
import com.sza.fastmediasorter.ui.common.helpers.OneTimeHintIds
import com.sza.fastmediasorter.ui.common.helpers.OneTimeHintManager
import com.sza.fastmediasorter.ui.common.input.UiSurface
import com.sza.fastmediasorter.ui.search.SavedSearchAdapter
import com.sza.fastmediasorter.ui.search.UnifiedSearchActivity
import com.sza.fastmediasorter.ui.search.UnifiedSearchEvent
import com.sza.fastmediasorter.ui.search.UnifiedSearchResultAdapter
import com.sza.fastmediasorter.ui.search.UnifiedSearchUiState
import com.sza.fastmediasorter.ui.search.UnifiedSearchViewModel
import com.sza.fastmediasorter.util.showBoundToHost
import com.sza.fastmediasorter.utils.collectOnLifecycle
import com.sza.fastmediasorter.utils.setOnClickListenerDebounced

/**
 * Owns all view wiring, insets, state rendering, and dialog flows for [UnifiedSearchActivity].
 */
class UnifiedSearchScreenManager(
    private val activity: FragmentActivity,
    private val binding: ActivityUnifiedSearchBinding,
    private val viewModel: UnifiedSearchViewModel,
    private val actionsManager: UnifiedSearchFileActionsManager,
) {

    private lateinit var resultAdapter: UnifiedSearchResultAdapter
    private lateinit var savedSearchAdapter: SavedSearchAdapter
    private val hintManager by lazy { OneTimeHintManager(activity) }
    private var suppressQueryWatcher = false
    private var lastRenderedRecentQueries: List<String> = emptyList()
    private val queryTextWatcher = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        override fun afterTextChanged(s: Editable?) {
            if (!suppressQueryWatcher) {
                viewModel.onQueryChanged(s?.toString().orEmpty())
            }
        }
    }
    private val lifecycleCleanupObserver = object : DefaultLifecycleObserver {
        override fun onDestroy(owner: LifecycleOwner) {
            binding.etSearchQuery.removeTextChangedListener(queryTextWatcher)
            owner.lifecycle.removeObserver(this)
        }
    }

    fun setupViews() {
        applySafeInsets()
        setupTopBar()
        setupQuickFilterChips()
        setupAdapters()
        setupRefreshAndLandingButtons()
        hintManager.bind(
            hintId = OneTimeHintIds.UNIFIED_SEARCH_LANDING,
            container = binding.layoutLandingHint,
            closeButton = binding.btnDismissLandingHint,
            focusFallback = { binding.etSearchQuery },
        )
    }

    fun observeData() {
        activity.collectOnLifecycle(viewModel.state) { state ->
            renderState(state)
        }
        activity.collectOnLifecycle(viewModel.events) { event ->
            handleEvent(event)
        }
    }

    private fun applySafeInsets() {
        val baseTop = binding.layoutSearchTopBar.paddingTop
        val baseLeft = binding.rootUnifiedSearch.paddingLeft
        val baseRight = binding.rootUnifiedSearch.paddingRight
        val baseBottom = binding.layoutSearchContent.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootUnifiedSearch) { view, insets ->
            val safe = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(baseLeft + safe.left, view.paddingTop, baseRight + safe.right, view.paddingBottom)
            binding.layoutSearchTopBar.setPadding(
                binding.layoutSearchTopBar.paddingLeft,
                baseTop + safe.top,
                binding.layoutSearchTopBar.paddingRight,
                binding.layoutSearchTopBar.paddingBottom,
            )
            binding.layoutSearchContent.setPadding(
                binding.layoutSearchContent.paddingLeft,
                binding.layoutSearchContent.paddingTop,
                binding.layoutSearchContent.paddingRight,
                baseBottom + safe.bottom,
            )
            insets
        }
        ViewCompat.requestApplyInsets(binding.rootUnifiedSearch)
    }

    private fun setupTopBar() {
        binding.btnBack.setOnClickListenerDebounced { activity.finish() }
        binding.btnHelp.setOnClickListenerDebounced {
            HelpOpenManager.open(activity, UnifiedSearchActivity::class.java.simpleName, UiSurface.BROWSE)
        }
        binding.btnSaveSearch.setOnClickListenerDebounced {
            showSaveSearchDialog(viewModel.state.value.filter)
        }
        binding.etSearchQuery.addTextChangedListener(queryTextWatcher)
        activity.lifecycle.addObserver(lifecycleCleanupObserver)
        binding.etSearchQuery.setOnEditorActionListener { _, actionId, _ ->
            val handled = actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE
            if (handled) viewModel.onQuerySubmitted()
            handled
        }
    }

    private fun setupQuickFilterChips() {
        chipBindings().forEach { (chip, filter) ->
            chip.setOnClickListener { viewModel.onToggleQuickFilter(filter) }
        }
    }

    private fun setupAdapters() {
        resultAdapter = UnifiedSearchResultAdapter(
            onItemClick = actionsManager::openInViewer,
            onItemMenuClick = actionsManager::showResultMenu,
        )
        binding.rvSearchResults.adapter = resultAdapter

        savedSearchAdapter = SavedSearchAdapter(
            onSelect = { entry -> viewModel.onApplySavedSearch(entry) },
            onDelete = { entry ->
                viewModel.onDeleteSavedSearch(entry.id, R.string.unified_search_deleted_toast)
            },
        )
        binding.rvSavedSearches.adapter = savedSearchAdapter
    }

    private fun setupRefreshAndLandingButtons() {
        val refreshClick = {
            if (viewModel.state.value.isRefreshingOnline) {
                viewModel.onCancelOnlineRefresh()
            } else {
                viewModel.onRefreshOnlineSources(
                    refreshedToastRes = R.string.unified_search_refreshed_toast,
                    noneToastRes = R.string.unified_search_refresh_none_toast,
                )
            }
        }
        binding.btnRefreshOnline.setOnClickListenerDebounced { refreshClick() }
        binding.btnEmptyRefreshOnline.setOnClickListenerDebounced { refreshClick() }
        binding.btnClearRecent.setOnClickListenerDebounced { viewModel.onClearRecentQueries() }
    }

    private fun renderState(state: UnifiedSearchUiState) {
        syncQueryField(state.filter.query)
        syncQuickFilterChips(state.filter.quickFilters)
        binding.btnSaveSearch.isEnabled = !state.filter.isEmpty()
        binding.progressSearch.isVisible = state.isSearching || state.isRefreshingOnline

        val isLanding = state.filter.isEmpty()
        renderStatusBar(state, isLanding)
        renderLanding(state, isLanding)
        renderResultsAndEmpty(state, isLanding)
    }

    private fun syncQueryField(query: String) {
        val currentText = binding.etSearchQuery.text?.toString().orEmpty()
        if (currentText != query) {
            suppressQueryWatcher = true
            binding.etSearchQuery.setText(query)
            binding.etSearchQuery.setSelection(query.length)
            suppressQueryWatcher = false
        }
    }

    private fun syncQuickFilterChips(active: Set<UnifiedSearchQuickFilter>) {
        chipBindings().forEach { (chip, filter) ->
            val checked = filter in active
            if (chip.isChecked != checked) {
                chip.isChecked = checked
            }
        }
    }

    private fun renderStatusBar(state: UnifiedSearchUiState, isLanding: Boolean) {
        val showRefresh = state.hasRefreshableRemoteSources || state.isRefreshingOnline
        val showSkipped = state.skippedSources.isNotEmpty()
        val showStatus = !isLanding && (showRefresh || showSkipped || state.results.isNotEmpty())
        binding.layoutStatusBar.isVisible = showStatus

        binding.tvResultSummary.text = if (state.isRefreshingOnline && state.refreshTotal > 0) {
            activity.getString(
                R.string.unified_search_refreshing_progress,
                state.refreshCompleted,
                state.refreshTotal,
                state.refreshCurrentName,
            )
        } else {
            activity.getString(R.string.unified_search_results_count, state.results.size)
        }

        binding.btnRefreshOnline.isVisible = showRefresh
        binding.btnRefreshOnline.text = activity.getString(
            if (state.isRefreshingOnline) {
                R.string.unified_search_cancel_refresh
            } else {
                R.string.unified_search_refresh_online
            }
        )

        binding.tvSkippedSources.isVisible = showSkipped
        if (showSkipped) {
            binding.tvSkippedSources.text = formatSkippedSources(state.skippedSources)
        }
    }

    private fun renderLanding(state: UnifiedSearchUiState, isLanding: Boolean) {
        binding.layoutLanding.isVisible = isLanding
        savedSearchAdapter.submitList(state.savedSearches)
        binding.layoutSavedSearchesSection.isVisible = state.savedSearches.isNotEmpty()
        binding.layoutRecentQueriesSection.isVisible = state.recentQueries.isNotEmpty()
        if (state.recentQueries != lastRenderedRecentQueries) {
            lastRenderedRecentQueries = state.recentQueries
            rebuildRecentQueryChips(state.recentQueries)
        }
    }

    private fun renderResultsAndEmpty(state: UnifiedSearchUiState, isLanding: Boolean) {
        resultAdapter.submitList(state.results)
        val hasResults = !isLanding && state.results.isNotEmpty()
        val showEmpty = !isLanding && !state.isSearching && state.results.isEmpty()
        binding.rvSearchResults.isVisible = hasResults
        binding.layoutEmptyState.isVisible = showEmpty
        if (showEmpty) {
            binding.tvEmptyMessage.text = buildEmptyStateMessage(state)
            binding.btnEmptyRefreshOnline.isVisible =
                state.hasRefreshableRemoteSources && !state.isRefreshingOnline
        }
    }

    private fun rebuildRecentQueryChips(queries: List<String>) {
        binding.chipGroupRecentQueries.removeAllViews()
        queries.forEach { query ->
            val chip = Chip(activity).apply {
                text = query
                isCheckable = false
                isFocusable = true
                setOnClickListener { viewModel.onSelectRecentQuery(query) }
            }
            binding.chipGroupRecentQueries.addView(chip)
        }
    }

    private fun formatSkippedSources(skipped: List<SkippedSearchSource>): String {
        val parts = skipped.map { source ->
            val reasonRes = when (source.reason) {
                SkippedSourceReason.PIN_LOCKED -> R.string.unified_search_skip_reason_locked
                SkippedSourceReason.OFFLINE -> R.string.unified_search_skip_reason_offline
                SkippedSourceReason.DISABLED -> R.string.unified_search_skip_reason_disabled
            }
            activity.getString(reasonRes, source.resourceName)
        }
        return activity.getString(
            R.string.unified_search_skipped_banner,
            skipped.size,
            parts.joinToString(LIST_SEPARATOR),
        )
    }

    private fun buildEmptyStateMessage(state: UnifiedSearchUiState): String {
        val names = state.searchedSourceNames
        return when {
            names.isEmpty() -> activity.getString(R.string.unified_search_empty_no_sources)
            state.usedCachedRemote || state.hasRefreshableRemoteSources -> activity.getString(
                R.string.unified_search_empty_searched_cached,
                names.joinToString(LIST_SEPARATOR),
            )
            else -> activity.getString(
                R.string.unified_search_empty_searched,
                names.joinToString(LIST_SEPARATOR),
            )
        }
    }

    private fun showSaveSearchDialog(filter: UnifiedSearchFilter) {
        if (filter.isEmpty()) return
        val input = EditText(activity).apply {
            hint = activity.getString(R.string.unified_search_save_name_hint)
            setText(defaultSavedSearchName(filter))
            setSelection(text.length)
            setSingleLine(true)
        }
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.unified_search_save_dialog_title)
            .setView(input)
            .setPositiveButton(R.string.save) { _, _ ->
                val chosenName = input.text?.toString().orEmpty().trim()
                    .ifEmpty { defaultSavedSearchName(filter) }
                viewModel.onSaveCurrentSearch(chosenName, R.string.unified_search_saved_toast)
            }
            .setNegativeButton(R.string.cancel, null)
            .showBoundToHost(activity)
    }

    private fun defaultSavedSearchName(filter: UnifiedSearchFilter): String {
        val parts = mutableListOf<String>()
        if (filter.query.isNotBlank()) parts.add(filter.query.trim())
        filter.quickFilters.sortedBy { it.ordinal }.forEach { chip ->
            parts.add(activity.getString(chipLabelRes(chip)))
        }
        return parts.joinToString(" ").ifBlank { activity.getString(R.string.unified_search_title) }
    }

    private fun chipLabelRes(chip: UnifiedSearchQuickFilter): Int = when (chip) {
        UnifiedSearchQuickFilter.PHOTOS -> R.string.unified_search_chip_photos
        UnifiedSearchQuickFilter.VIDEOS -> R.string.unified_search_chip_videos
        UnifiedSearchQuickFilter.AUDIO -> R.string.unified_search_chip_audio
        UnifiedSearchQuickFilter.DOCUMENTS -> R.string.unified_search_chip_documents
        UnifiedSearchQuickFilter.FAVORITES -> R.string.unified_search_chip_favorites
        UnifiedSearchQuickFilter.LARGE_FILES -> R.string.unified_search_chip_large
        UnifiedSearchQuickFilter.RECENT -> R.string.unified_search_chip_recent
    }

    private fun chipBindings(): List<Pair<Chip, UnifiedSearchQuickFilter>> = listOf(
        binding.chipPhotos to UnifiedSearchQuickFilter.PHOTOS,
        binding.chipVideos to UnifiedSearchQuickFilter.VIDEOS,
        binding.chipAudio to UnifiedSearchQuickFilter.AUDIO,
        binding.chipDocuments to UnifiedSearchQuickFilter.DOCUMENTS,
        binding.chipFavorites to UnifiedSearchQuickFilter.FAVORITES,
        binding.chipLargeFiles to UnifiedSearchQuickFilter.LARGE_FILES,
        binding.chipRecent to UnifiedSearchQuickFilter.RECENT,
    )

    private fun handleEvent(event: UnifiedSearchEvent) {
        when (event) {
            is UnifiedSearchEvent.ShowMessageRes -> {
                val msg = event.intArg?.let { activity.getString(event.resId, it) }
                    ?: activity.getString(event.resId)
                Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
            }
            is UnifiedSearchEvent.DispatchResourceAction -> actionsManager.dispatchResourceAction(
                item = event.item,
                resource = event.resource,
                settings = event.settings,
                actionKind = event.actionKind,
            )
        }
    }

    private companion object {
        const val LIST_SEPARATOR = ", "
    }
}
