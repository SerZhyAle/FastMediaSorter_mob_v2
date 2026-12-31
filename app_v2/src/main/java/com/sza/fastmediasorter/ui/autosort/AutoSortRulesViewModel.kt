package com.sza.fastmediasorter.ui.autosort

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.allowsWriteOperations
import com.sza.fastmediasorter.domain.model.autosort.AutoSortExecutionResult
import com.sza.fastmediasorter.domain.model.autosort.AutoSortPreview
import com.sza.fastmediasorter.domain.model.autosort.AutoSortProgress
import com.sza.fastmediasorter.domain.model.autosort.AutoSortRule
import com.sza.fastmediasorter.domain.model.autosort.AutoSortStarterTemplate
import com.sza.fastmediasorter.domain.model.autosort.AutoSortUndoRecord
import com.sza.fastmediasorter.domain.model.autosort.AutoSortValidationIssue
import com.sza.fastmediasorter.domain.usecase.GetResourcesUseCase
import com.sza.fastmediasorter.domain.usecase.autosort.ApplyAutoSortStarterTemplateUseCase
import com.sza.fastmediasorter.domain.usecase.autosort.DeleteAutoSortRuleUseCase
import com.sza.fastmediasorter.domain.usecase.autosort.ExecuteAutoSortRulesUseCase
import com.sza.fastmediasorter.domain.usecase.autosort.GetAutoSortRulesUseCase
import com.sza.fastmediasorter.domain.usecase.autosort.PreviewAutoSortRulesUseCase
import com.sza.fastmediasorter.domain.usecase.autosort.ReorderAutoSortRulesUseCase
import com.sza.fastmediasorter.domain.usecase.autosort.SaveAutoSortRuleUseCase
import com.sza.fastmediasorter.domain.usecase.autosort.UndoAutoSortBatchUseCase
import com.sza.fastmediasorter.ui.common.ConsentGate
import com.sza.fastmediasorter.util.VirtualPathUtils
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

/** Where a starter template's rules go, or why they go nowhere. */
sealed interface TemplateSource {
    data class Folder(val id: Long) : TemplateSource

    /** The chosen source is a virtual collection, which has no subfolders for the rules to move into. */
    data object NotAFolder : TemplateSource

    data object NoWritableFolder : TemplateSource
}

/** With no source chosen, the first folder that can be written to; a virtual collection is never one. */
internal fun resolveTemplateSource(selectedId: Long?, resources: List<MediaResource>): TemplateSource {
    if (selectedId == null) {
        val first = resources.firstOrNull { it.allowsWriteOperations() && !VirtualPathUtils.isVirtualPath(it.path) }
        return first?.let { TemplateSource.Folder(it.id) } ?: TemplateSource.NoWritableFolder
    }
    val selected = resources.firstOrNull { it.id == selectedId }
    val isCollection = selected != null && VirtualPathUtils.isVirtualPath(selected.path)
    return if (isCollection) TemplateSource.NotAFolder else TemplateSource.Folder(selectedId)
}

/** Coordinates saved auto-sort rules, dry-run preview, batch execution, and Undo via domain use cases. */
@HiltViewModel
@Suppress("LongParameterList", "TooManyFunctions")
class AutoSortRulesViewModel @Inject constructor(
    getAutoSortRulesUseCase: GetAutoSortRulesUseCase,
    getResourcesUseCase: GetResourcesUseCase,
    private val saveAutoSortRuleUseCase: SaveAutoSortRuleUseCase,
    private val deleteAutoSortRuleUseCase: DeleteAutoSortRuleUseCase,
    private val reorderAutoSortRulesUseCase: ReorderAutoSortRulesUseCase,
    private val applyStarterTemplateUseCase: ApplyAutoSortStarterTemplateUseCase,
    private val previewAutoSortRulesUseCase: PreviewAutoSortRulesUseCase,
    private val executeAutoSortRulesUseCase: ExecuteAutoSortRulesUseCase,
    private val undoAutoSortBatchUseCase: UndoAutoSortBatchUseCase,
) : ViewModel() {

    private val _selectedSourceId = MutableStateFlow<Long?>(null)
    val selectedSourceId: StateFlow<Long?> = _selectedSourceId.asStateFlow()

    val resources: StateFlow<List<MediaResource>> = getResourcesUseCase()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), emptyList())

    // Derived on read, not a second StateFlow: a WhileSubscribed flow nobody collects stays empty.
    val writableResources: List<MediaResource>
        get() = resources.value.filter { it.allowsWriteOperations() }

    private val allRules: StateFlow<List<AutoSortRule>> = getAutoSortRulesUseCase()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), emptyList())

    val rules: StateFlow<List<AutoSortRule>> = combine(allRules, _selectedSourceId) { list, srcId ->
        if (srcId == null) list else list.filter { it.sourceResourceId == srcId }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), emptyList())

    val consentGate = ConsentGate()

    private val _previewState = MutableStateFlow<AutoSortPreview?>(null)
    val previewState: StateFlow<AutoSortPreview?> = _previewState.asStateFlow()

    private val _executionProgress = MutableStateFlow<AutoSortProgress?>(null)
    val executionProgress: StateFlow<AutoSortProgress?> = _executionProgress.asStateFlow()

    private val _lastResult = MutableStateFlow<AutoSortExecutionResult?>(null)
    val lastResult: StateFlow<AutoSortExecutionResult?> = _lastResult.asStateFlow()

    private val _blockingIssue = MutableStateFlow<AutoSortValidationIssue?>(null)
    val blockingIssue: StateFlow<AutoSortValidationIssue?> = _blockingIssue.asStateFlow()

    private val _undoMessage = MutableStateFlow<Int?>(null)
    val undoMessage: StateFlow<Int?> = _undoMessage.asStateFlow()

    private var unlockedSourceId: Long? = null
    private var executionJob: Job? = null
    private var cancelRequested = false

    fun setInitialSource(sourceResourceId: Long?, pinUnlocked: Boolean) {
        if (sourceResourceId != null && _selectedSourceId.value == null) {
            _selectedSourceId.value = sourceResourceId
            if (pinUnlocked) unlockedSourceId = sourceResourceId
        }
    }

    fun setSourceFilter(sourceResourceId: Long?) {
        _selectedSourceId.value = sourceResourceId
    }

    fun resourceNameOf(id: Long): String? = resources.value.firstOrNull { it.id == id }?.name

    fun saveRule(rule: AutoSortRule) {
        viewModelScope.launch {
            runCatching { saveAutoSortRuleUseCase(rule) }
                .onFailure { throwable ->
                    if (throwable is Exception) throwable.rethrowIfCancellation()
                    Timber.w(throwable, "AutoSortRulesViewModel: saveRule failed")
                }
        }
    }

    fun toggleRule(rule: AutoSortRule, enabled: Boolean) {
        saveRule(rule.copy(isEnabled = enabled))
    }

    fun deleteRule(ruleId: Long) {
        viewModelScope.launch { deleteAutoSortRuleUseCase(ruleId) }
    }

    fun moveRule(rule: AutoSortRule, moveUp: Boolean) {
        viewModelScope.launch {
            reorderAutoSortRulesUseCase.moveRule(rule.sourceResourceId, rule.id, moveUp)
        }
    }

    fun applyStarterTemplate(
        template: AutoSortStarterTemplate,
        labels: ApplyAutoSortStarterTemplateUseCase.TemplateRuleLabels,
    ): TemplateSource {
        val source = resolveTemplateSource(_selectedSourceId.value, resources.value)
        if (source is TemplateSource.Folder) {
            _selectedSourceId.value = source.id
            viewModelScope.launch {
                applyStarterTemplateUseCase(source.id, template, labels)
            }
        }
        return source
    }

    fun buildPreview(singleRuleId: Long? = null) {
        val sourceId = _selectedSourceId.value
            ?: rules.value.firstOrNull()?.sourceResourceId
            ?: writableResources.firstOrNull()?.id
            ?: return
        viewModelScope.launch {
            val preview = previewAutoSortRulesUseCase(
                sourceResourceId = sourceId,
                singleRuleId = singleRuleId,
                sourcePinUnlocked = unlockedSourceId == sourceId,
            )
            if (preview.blockingIssue != null) {
                _blockingIssue.value = preview.blockingIssue
            } else {
                _previewState.value = preview
            }
        }
    }

    fun togglePreviewItem(filePath: String, selected: Boolean) {
        val current = _previewState.value ?: return
        val updatedItems = current.items.map { item ->
            if (item.file.path == filePath) item.copy(selected = selected) else item
        }
        val selectedFolders = updatedItems.filter { it.selected }.map { it.targetDirectoryPath }.distinct().size
        _previewState.value = current.copy(items = updatedItems, targetFolderCount = selectedFolders)
    }

    fun setAllPreviewSelected(selected: Boolean) {
        val current = _previewState.value ?: return
        val updatedItems = current.items.map { it.copy(selected = selected) }
        val selectedFolders = if (selected) {
            updatedItems.map { it.targetDirectoryPath }.distinct().size
        } else {
            0
        }
        _previewState.value = current.copy(items = updatedItems, targetFolderCount = selectedFolders)
    }

    fun dismissPreview() {
        if (executionJob?.isActive != true) {
            _previewState.value = null
            _executionProgress.value = null
        }
    }

    fun executeSelectedPreview() {
        val preview = _previewState.value ?: return
        val sourceId = preview.sourceResource?.id ?: return
        cancelRequested = false
        executionJob = viewModelScope.launch {
            val result = executeAutoSortRulesUseCase(
                sourceResourceId = sourceId,
                items = preview.items,
                onProgress = { progress -> _executionProgress.value = progress },
                isCancelled = { cancelRequested },
                askConsent = { consentGate.ask(it) },
            )
            _executionProgress.value = null
            _previewState.value = null
            if (result.blockingIssue != null) {
                _blockingIssue.value = result.blockingIssue
            } else {
                _lastResult.value = result
            }
        }
    }

    fun cancelExecution() {
        cancelRequested = true
    }

    fun undoLastBatch() {
        val records: List<AutoSortUndoRecord> = _lastResult.value?.undoRecords.orEmpty()
        if (records.isEmpty()) return
        viewModelScope.launch {
            val undoResult = undoAutoSortBatchUseCase(records)
            _lastResult.value = null
            _undoMessage.value = undoResult.restoredCount
        }
    }

    fun clearBlockingIssue() {
        _blockingIssue.value = null
    }

    fun clearUndoMessage() {
        _undoMessage.value = null
    }

    private companion object {
        const val STOP_TIMEOUT_MS = 5000L
    }
}
