package com.sza.fastmediasorter.ui.search

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.search.SavedSearchEntry
import com.sza.fastmediasorter.domain.model.search.SkippedSearchSource
import com.sza.fastmediasorter.domain.model.search.UnifiedSearchFilter
import com.sza.fastmediasorter.domain.model.search.UnifiedSearchQuickFilter
import com.sza.fastmediasorter.domain.model.search.UnifiedSearchResultItem
import com.sza.fastmediasorter.domain.usecase.FileOperationResult
import com.sza.fastmediasorter.domain.usecase.FileOperationUseCase
import com.sza.fastmediasorter.domain.usecase.GetDestinationsUseCase
import com.sza.fastmediasorter.domain.usecase.filesInSystemTrash
import com.sza.fastmediasorter.domain.usecase.search.DeleteSearchResultFileUseCase
import com.sza.fastmediasorter.domain.usecase.search.ExecuteUnifiedSearchUseCase
import com.sza.fastmediasorter.domain.usecase.search.ManageRecentSearchQueriesUseCase
import com.sza.fastmediasorter.domain.usecase.search.ManageSavedSearchesUseCase
import com.sza.fastmediasorter.domain.usecase.search.RefreshUnifiedSearchSourcesUseCase
import com.sza.fastmediasorter.ui.common.ConsentGate
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

/** Actions that require loading the owning [MediaResource] and [AppSettings] before dispatch. */
enum class SearchResultActionKind {
    SHARE,
    COPY,
    MOVE,
}

/** UI state rendered by [com.sza.fastmediasorter.ui.search.helpers.UnifiedSearchScreenManager]. */
data class UnifiedSearchUiState(
    val filter: UnifiedSearchFilter = UnifiedSearchFilter(),
    val results: List<UnifiedSearchResultItem> = emptyList(),
    val searchedSourceNames: List<String> = emptyList(),
    val skippedSources: List<SkippedSearchSource> = emptyList(),
    val usedCachedRemote: Boolean = false,
    val hasRefreshableRemoteSources: Boolean = false,
    val isSearching: Boolean = false,
    val isRefreshingOnline: Boolean = false,
    val refreshCompleted: Int = 0,
    val refreshTotal: Int = 0,
    val refreshCurrentName: String = "",
    val savedSearches: List<SavedSearchEntry> = emptyList(),
    val recentQueries: List<String> = emptyList(),
)

/** One-shot UI events emitted by [UnifiedSearchViewModel]. */
sealed interface UnifiedSearchEvent {
    data class ShowMessageRes(val resId: Int, val intArg: Int? = null) : UnifiedSearchEvent
    data class DispatchResourceAction(
        val item: UnifiedSearchResultItem,
        val resource: MediaResource,
        val settings: AppSettings,
        val actionKind: SearchResultActionKind,
    ) : UnifiedSearchEvent
}

@HiltViewModel
class UnifiedSearchViewModel @Inject constructor(
    private val executeUnifiedSearchUseCase: ExecuteUnifiedSearchUseCase,
    private val refreshUnifiedSearchSourcesUseCase: RefreshUnifiedSearchSourcesUseCase,
    private val manageSavedSearchesUseCase: ManageSavedSearchesUseCase,
    private val manageRecentSearchQueriesUseCase: ManageRecentSearchQueriesUseCase,
    private val deleteSearchResultFileUseCase: DeleteSearchResultFileUseCase,
    val fileOperationUseCase: FileOperationUseCase,
    val getDestinationsUseCase: GetDestinationsUseCase,
) : ViewModel() {

    private val _state = MutableStateFlow(UnifiedSearchUiState())
    val state: StateFlow<UnifiedSearchUiState> = _state.asStateFlow()

    private val _events = Channel<UnifiedSearchEvent>(Channel.BUFFERED)
    val events: Flow<UnifiedSearchEvent> = _events.receiveAsFlow()

    val consentGate = ConsentGate()

    private var searchJob: Job? = null
    private var refreshJob: Job? = null
    private var lastRefreshFailedSources: List<SkippedSearchSource> = emptyList()

    init {
        observeSavedAndRecent()
    }

    private fun observeSavedAndRecent() {
        viewModelScope.launch {
            manageSavedSearchesUseCase.observe().collect { saved ->
                _state.update { it.copy(savedSearches = saved) }
            }
        }
        viewModelScope.launch {
            manageRecentSearchQueriesUseCase.observe().collect { recent ->
                _state.update { it.copy(recentQueries = recent) }
            }
        }
    }

    fun onQueryChanged(query: String) {
        if (query == _state.value.filter.query) return
        val nextFilter = _state.value.filter.copy(query = query)
        _state.update { it.copy(filter = nextFilter) }
        scheduleSearch(nextFilter, debounceMs = QUERY_DEBOUNCE_MS)
    }

    fun onQuerySubmitted() {
        val current = _state.value.filter
        val trimmed = current.query.trim()
        if (trimmed.isNotEmpty()) {
            viewModelScope.launch { manageRecentSearchQueriesUseCase.record(trimmed) }
        }
        scheduleSearch(current, debounceMs = 0L)
    }

    fun onToggleQuickFilter(chip: UnifiedSearchQuickFilter) {
        val current = _state.value.filter
        val updatedChips = if (chip in current.quickFilters) {
            current.quickFilters - chip
        } else {
            current.quickFilters + chip
        }
        val nextFilter = current.copy(quickFilters = updatedChips)
        _state.update { it.copy(filter = nextFilter) }
        scheduleSearch(nextFilter, debounceMs = 0L)
    }

    fun onApplySavedSearch(entry: SavedSearchEntry) {
        val nextFilter = UnifiedSearchFilter(
            query = entry.query,
            quickFilters = entry.quickFilters,
        )
        _state.update { it.copy(filter = nextFilter) }
        scheduleSearch(nextFilter, debounceMs = 0L)
    }

    fun onSelectRecentQuery(query: String) {
        val nextFilter = _state.value.filter.copy(query = query)
        _state.update { it.copy(filter = nextFilter) }
        viewModelScope.launch { manageRecentSearchQueriesUseCase.record(query) }
        scheduleSearch(nextFilter, debounceMs = 0L)
    }

    fun onSaveCurrentSearch(name: String, savedMessageRes: Int) {
        val currentFilter = _state.value.filter
        viewModelScope.launch {
            if (manageSavedSearchesUseCase.save(name, currentFilter)) {
                _events.trySend(UnifiedSearchEvent.ShowMessageRes(savedMessageRes))
            }
        }
    }

    fun onDeleteSavedSearch(id: String, deletedMessageRes: Int) {
        viewModelScope.launch {
            manageSavedSearchesUseCase.delete(id)
            _events.trySend(UnifiedSearchEvent.ShowMessageRes(deletedMessageRes))
        }
    }

    fun onClearRecentQueries() {
        viewModelScope.launch {
            manageRecentSearchQueriesUseCase.clear()
        }
    }

    fun onRefreshOnlineSources(refreshedToastRes: Int, noneToastRes: Int) {
        if (_state.value.isRefreshingOnline) return
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            _state.update {
                it.copy(
                    isRefreshingOnline = true,
                    refreshCompleted = 0,
                    refreshTotal = 0,
                    refreshCurrentName = "",
                )
            }
            try {
                val refreshResult = refreshUnifiedSearchSourcesUseCase { done, total, name ->
                    _state.update {
                        it.copy(
                            refreshCompleted = done,
                            refreshTotal = total,
                            refreshCurrentName = name,
                        )
                    }
                }
                lastRefreshFailedSources = refreshResult.failedSources
                if (refreshResult.refreshedCount > 0) {
                    _events.trySend(
                        UnifiedSearchEvent.ShowMessageRes(
                            resId = refreshedToastRes,
                            intArg = refreshResult.refreshedCount,
                        )
                    )
                } else {
                    _events.trySend(UnifiedSearchEvent.ShowMessageRes(noneToastRes))
                }
                if (!_state.value.filter.isEmpty()) {
                    scheduleSearch(_state.value.filter, debounceMs = 0L)
                }
            } finally {
                _state.update { it.copy(isRefreshingOnline = false) }
            }
        }
    }

    fun onCancelOnlineRefresh() {
        refreshJob?.cancel()
        refreshJob = null
        _state.update { it.copy(isRefreshingOnline = false) }
    }

    fun onRequestResourceAction(item: UnifiedSearchResultItem, actionKind: SearchResultActionKind) {
        viewModelScope.launch {
            val resource = deleteSearchResultFileUseCase.getResourceForItem(item.resourceId)
            if (resource != null) {
                val settings = deleteSearchResultFileUseCase.getSettingsSnapshot()
                _events.trySend(
                    UnifiedSearchEvent.DispatchResourceAction(item, resource, settings, actionKind)
                )
            }
        }
    }

    fun onDeleteResultConfirmed(
        item: UnifiedSearchResultItem,
        deletedToastRes: Int,
        failedToastRes: Int,
    ) {
        viewModelScope.launch {
            val result = deleteSearchResultFileUseCase.deleteFile(item) { consentGate.ask(it) }
            val removed = result is FileOperationResult.Success ||
                result is FileOperationResult.PartialSuccess
            if (removed) {
                removeResultFromState(item)
                // Android's own delete leaves nothing in the trash, so the message must not promise it.
                val forGood = (result as? FileOperationResult.Success)?.softDeleteFallbackPaths?.isNotEmpty() == true
                val messageRes = when {
                    forGood -> R.string.delete_trash_unavailable_fallback_to_hard_delete
                    result.filesInSystemTrash.isNotEmpty() -> R.string.delete_moved_to_system_trash
                    else -> deletedToastRes
                }
                _events.trySend(UnifiedSearchEvent.ShowMessageRes(messageRes))
            } else {
                Timber.w("UnifiedSearchViewModel: delete failed for %s (%s)", item.file.path, result)
                _events.trySend(UnifiedSearchEvent.ShowMessageRes(failedToastRes))
            }
        }
    }

    fun onResultMoved(item: UnifiedSearchResultItem) {
        viewModelScope.launch {
            deleteSearchResultFileUseCase.removeFromCacheAfterMove(item.resourceId, item.file.path)
            removeResultFromState(item)
        }
    }

    private fun removeResultFromState(item: UnifiedSearchResultItem) {
        _state.update { current ->
            current.copy(
                results = current.results.filterNot {
                    it.resourceId == item.resourceId && it.file.path == item.file.path
                }
            )
        }
    }

    private fun scheduleSearch(filter: UnifiedSearchFilter, debounceMs: Long) {
        searchJob?.cancel()
        if (filter.isEmpty()) {
            _state.update {
                it.copy(
                    results = emptyList(),
                    searchedSourceNames = emptyList(),
                    skippedSources = emptyList(),
                    usedCachedRemote = false,
                    hasRefreshableRemoteSources = false,
                    isSearching = false,
                )
            }
            return
        }
        searchJob = viewModelScope.launch {
            if (debounceMs > 0L) delay(debounceMs)
            _state.update { it.copy(isSearching = true) }
            try {
                val outcome = executeUnifiedSearchUseCase(filter)
                val mergedSkipped = (outcome.skippedSources + lastRefreshFailedSources)
                    .distinctBy { it.resourceId }
                _state.update {
                    it.copy(
                        results = outcome.results,
                        searchedSourceNames = outcome.searchedSourceNames,
                        skippedSources = mergedSkipped,
                        usedCachedRemote = outcome.usedCachedRemote,
                        hasRefreshableRemoteSources = outcome.hasRefreshableRemoteSources,
                        isSearching = false,
                    )
                }
            } finally {
                _state.update { it.copy(isSearching = false) }
            }
        }
    }

    private companion object {
        const val QUERY_DEBOUNCE_MS = 250L
    }
}
