package com.sza.fastmediasorter.ui.duplicates

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.di.ApplicationScope
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.core.security.SourcePinProofs
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.domain.model.DuplicateDetectionResult
import com.sza.fastmediasorter.domain.model.DuplicateGroup
import com.sza.fastmediasorter.domain.model.DuplicateScanProgress
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.ScanPhase
import com.sza.fastmediasorter.domain.mutation.MutationRecorder
import com.sza.fastmediasorter.domain.repository.DuplicateHashRepository
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import com.sza.fastmediasorter.domain.usecase.DeleteFilesUseCase
import com.sza.fastmediasorter.domain.usecase.DeleteWithConsentUseCase
import com.sza.fastmediasorter.domain.usecase.DetectDuplicatesUseCase
import com.sza.fastmediasorter.domain.usecase.RefreshResourceFileCountsUseCase
import com.sza.fastmediasorter.ui.common.ConsentGate
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import timber.log.Timber
import java.io.File
import javax.inject.Inject

data class DuplicatesState(
    val availableResources: List<MediaResource> = emptyList(),
    val selectedResourceIds: Set<Long> = emptySet(),
    val scanState: ScanState = ScanState.Idle,
    val result: DuplicateDetectionResult? = null,
    val selectedFilePaths: Set<String> = emptySet(),
    /** ID ресурса, переданного при запуске - выводится первым в списке и предвыбирается. */
    val pinnedResourceId: Long? = null,
    val useTrash: Boolean = false,
)

sealed class ScanState {
    object Idle : ScanState()
    data class Running(val progress: DuplicateScanProgress) : ScanState()
    data class Error(val message: String) : ScanState()
}

sealed class DuplicatesEvent {
    data class ShowNetworkWarning(val networkResourceCount: Int) : DuplicatesEvent()
    data class RequestResourcePin(val resource: MediaResource) : DuplicatesEvent()
    data class ShowError(val message: String) : DuplicatesEvent()
    data class FileDeleted(val path: String, val inSystemTrash: Boolean = false) : DuplicatesEvent()
    object ScanComplete : DuplicatesEvent()
    data class BatchDeletionComplete(val inSystemTrash: Boolean) : DuplicatesEvent()
}

@HiltViewModel
@Suppress("LongParameterList") // Injected collaborators, one per concern.
class DuplicatesViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val resourceRepository: ResourceRepository,
    private val detectDuplicatesUseCase: DetectDuplicatesUseCase,
    private val deleteFilesUseCase: DeleteFilesUseCase,
    private val deleteWithConsent: DeleteWithConsentUseCase,
    private val hashRepository: DuplicateHashRepository,
    private val mutationRecorder: MutationRecorder,
    private val refreshResourceFileCounts: RefreshResourceFileCountsUseCase,
    @param:ApplicationScope private val applicationScope: CoroutineScope,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) : ViewModel() {

    private val _state = MutableStateFlow(DuplicatesState())
    val state: StateFlow<DuplicatesState> = _state.asStateFlow()

    private val _events = Channel<DuplicatesEvent>(Channel.BUFFERED)
    val events: Flow<DuplicatesEvent> = _events.receiveAsFlow()

    val consentGate = ConsentGate()

    /** Установлен из Fragment при запуске с EXTRA_RESOURCE_ID. */
    private var pendingPinnedResourceId: Long? = null

    // Per-session verified source ids (SOURCE-PIN 0.1 rule 2): never shared across sources or new screens.
    private val unlockedResourceIds = mutableSetOf<Long>()
    private var pendingScanNetworkConfirmed = false

    /** true - после завершения скана автоматически удалить выбранные дубликаты. */
    var autoDeleteMode: Boolean = false
        private set

    init {
        loadResources()
        observeTrashSetting()
    }

    private fun observeTrashSetting() {
        viewModelScope.launch {
            deleteFilesUseCase.observeUseTrash().collect { useTrash ->
                _state.update { it.copy(useTrash = useTrash) }
            }
        }
    }

    /**
     * Вызывается из Fragment при наличии EXTRA_RESOURCE_ID / EXTRA_AUTO_DELETE.
     * Предвыбирает переданный ресурс и помечает его как «прикреплённый» (отображается первым).
     */
    fun initWithResource(resourceId: Long, autoDelete: Boolean, launchProof: String? = null) {
        autoDeleteMode = autoDelete
        pendingPinnedResourceId = resourceId
        if (SourcePinProofs.redeem(launchProof, resourceId)) {
            unlockedResourceIds += resourceId
        }
        // Если ресурсы уже загружены - применяем сразу
        if (_state.value.availableResources.isNotEmpty()) {
            applyPinnedResource(resourceId)
        }
    }

    private fun applyPinnedResource(resourceId: Long) {
        _state.update { current ->
            current.copy(
                pinnedResourceId = resourceId,
                selectedResourceIds = setOf(resourceId)
            )
        }
        Timber.d("DuplicatesViewModel: pinned resourceId=$resourceId, autoDelete=$autoDeleteMode")
    }

    private fun loadResources() {
        viewModelScope.launch {
            try {
                val resources = resourceRepository.getAllResourcesSync()
                _state.update { it.copy(availableResources = resources) }
                // Применяем отложенный pinned-ресурс, если был установлен до загрузки
                val pending = pendingPinnedResourceId
                if (pending != null) applyPinnedResource(pending)
            } catch (e: Exception) {
                Timber.e(e, "DuplicatesViewModel: failed to load resources")
            }
        }
    }

    fun toggleResourceSelection(resourceId: Long) {
        _state.update { current ->
            val selected = current.selectedResourceIds.toMutableSet()
            if (selected.contains(resourceId)) selected.remove(resourceId) else selected.add(resourceId)
            current.copy(selectedResourceIds = selected)
        }
    }

    fun startScan() {
        val selectedIds = _state.value.selectedResourceIds.toList()
        if (selectedIds.isEmpty()) return
        pendingScanNetworkConfirmed = false
        proceedWithScan(selectedIds)
    }

    fun onResourcePinValidated(resourceId: Long) {
        unlockedResourceIds += resourceId
        val selectedIds = _state.value.selectedResourceIds.toList()
        if (selectedIds.isNotEmpty()) {
            proceedWithScan(selectedIds)
        }
    }

    fun onResourcePinCancelled() {
        pendingScanNetworkConfirmed = false
    }

    fun startScanConfirmed() {
        val selectedIds = _state.value.selectedResourceIds.toList()
        if (selectedIds.isEmpty()) return
        pendingScanNetworkConfirmed = true
        proceedWithScan(selectedIds)
    }

    private fun proceedWithScan(selectedIds: List<Long>) {
        val lockedResource = nextLockedSelectedResource(selectedIds)
        val networkCount = selectedNetworkResourceCount(selectedIds)
        when {
            lockedResource != null -> viewModelScope.launch {
                _events.send(DuplicatesEvent.RequestResourcePin(lockedResource))
            }
            !pendingScanNetworkConfirmed && networkCount > 0 -> viewModelScope.launch {
                _events.send(DuplicatesEvent.ShowNetworkWarning(networkCount))
            }
            else -> doStartScan(selectedIds)
        }
    }

    private fun nextLockedSelectedResource(selectedIds: List<Long>): MediaResource? =
        _state.value.availableResources.firstOrNull { resource ->
            resource.id in selectedIds && resource.isPinProtected && resource.id !in unlockedResourceIds
        }

    private fun selectedNetworkResourceCount(selectedIds: List<Long>): Int =
        _state.value.availableResources.count { it.id in selectedIds && it.type.isNetworkResource }

    private var scanJob: kotlinx.coroutines.Job? = null

    private fun doStartScan(resourceIds: List<Long>) {
        val resources = _state.value.availableResources.filter { it.id in resourceIds }
        // Defense in depth: never list or hash a PIN-protected source without session proof.
        if (resources.any { it.isPinProtected && it.id !in unlockedResourceIds }) {
            Timber.w("DuplicatesViewModel: blocked scan of unverified PIN-protected resource")
            return
        }
        scanJob?.cancel()
        scanJob = viewModelScope.launch(ioDispatcher) {
            try {
                detectDuplicatesUseCase.detect(resources).collect { emission ->
                    when (emission) {
                        is DuplicateScanProgress -> {
                            _state.update { it.copy(scanState = ScanState.Running(emission)) }
                        }
                        is DuplicateDetectionResult -> {
                            // Only "find and delete" preselects: otherwise one tap on Delete
                            // would remove files from collapsed groups the user never opened.
                            val initialSelection =
                                if (autoDeleteMode) extraCopyPaths(emission.groups) else emptySet()
                            _state.update {
                                it.copy(
                                    scanState = ScanState.Idle,
                                    result = emission,
                                    selectedFilePaths = initialSelection
                                )
                            }
                            _events.send(DuplicatesEvent.ScanComplete)
                        }
                    }
                }
            } catch (e: Exception) {
                if (e !is kotlinx.coroutines.CancellationException) {
                    Timber.e(e, "DuplicatesViewModel: scan failed")
                    val message = context.getString(R.string.duplicate_scan_failed)
                    _state.update { it.copy(scanState = ScanState.Error(message)) }
                    // One-shot toast: the Error state persists and is re-delivered on every collection.
                    _events.send(DuplicatesEvent.ShowError(message))
                }
            }
        }
    }

    fun cancelScan() {
        scanJob?.cancel()
        _state.update { it.copy(scanState = ScanState.Idle) }
    }

    fun toggleFileSelection(path: String) {
        _state.update { current ->
            val set = current.selectedFilePaths.toMutableSet()
            if (!set.add(path)) {
                set.remove(path)
            }
            current.copy(selectedFilePaths = set)
        }
    }

    /** Clears any selection; with nothing selected, selects every extra copy. */
    fun toggleExtraCopiesSelection() {
        _state.update { current ->
            val selection = if (current.selectedFilePaths.isEmpty()) {
                extraCopyPaths(current.result?.groups.orEmpty())
            } else {
                emptySet()
            }
            current.copy(selectedFilePaths = selection)
        }
    }

    /** Every file but the oldest of each group, so one copy of each always survives. */
    private fun extraCopyPaths(groups: List<DuplicateGroup>): Set<String> =
        groups.flatMap { group -> group.files.sortedBy { it.lastModified }.drop(1) }
            .map { it.path }
            .toSet()

    /**
     * S0512: additive range selection for within-group drag-select. Unions [paths] into the
     * current selection in a single state mutation - additive (never deselects) so sweeping back
     * and forth over the same rows does not flip-flop their checkboxes.
     */
    fun selectFileRange(paths: List<String>) {
        if (paths.isEmpty()) return
        _state.update { current ->
            current.copy(selectedFilePaths = current.selectedFilePaths + paths)
        }
    }

    fun deleteSelectedFiles() {
        val selectedPaths = _state.value.selectedFilePaths
        if (selectedPaths.isEmpty()) return
        
        val result = _state.value.result ?: return
        val filesToDelete = result.groups.flatMap { it.files }.filter { it.path in selectedPaths }
        
        _state.update { it.copy(scanState = ScanState.Running(DuplicateScanProgress(ScanPhase.DONE, 0, filesToDelete.size))) }
        
        viewModelScope.launch(ioDispatcher) {
            try {
                var inSystemTrash = false
                val confirmed = deleteWithConsent(
                    filesToDelete.map { it.toDeletableFile() },
                    onSystemTrash = { inSystemTrash = true },
                ) { consentGate.ask(it) }
                val confirmedFiles = filesToDelete.filter { it.path in confirmed }
                confirmedFiles.forEach { hashRepository.deleteHashEntry(it) }
                recordDeletedFiles(confirmedFiles)

                _state.update { current ->
                    val updatedResult = current.result?.let { oldResult ->
                        val updatedGroups = oldResult.groups.mapNotNull { g ->
                            val remaining = g.files.filter { it.path !in confirmed }
                            if (remaining.size >= 2) g.copy(files = remaining) else null
                        }
                        oldResult.copy(
                            groups = updatedGroups,
                            totalWastedBytes = updatedGroups.sumOf { it.fileSize * (it.files.size - 1) }
                        )
                    }
                    current.copy(
                        scanState = ScanState.Idle,
                        result = updatedResult,
                        selectedFilePaths = current.selectedFilePaths - confirmed
                    )
                }
                if (confirmedFiles.size == filesToDelete.size) {
                    _events.send(DuplicatesEvent.BatchDeletionComplete(inSystemTrash))
                } else {
                    // BatchDeletionComplete finishes the screen; a partial delete must keep the failed rows visible.
                    Timber.w(
                        "DuplicatesViewModel: batch delete confirmed ${confirmedFiles.size} of ${filesToDelete.size}"
                    )
                    _events.send(DuplicatesEvent.ShowError(context.getString(R.string.delete_failed)))
                }
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.e(e, "DuplicatesViewModel: deleteSelectedFiles failed")
                _state.update { it.copy(scanState = ScanState.Idle) }
                _events.send(DuplicatesEvent.ShowError(context.getString(R.string.delete_failed)))
            }
        }
    }

    // java.io.File collapses the "//" of content://, smb:// and other scheme paths.
    private fun MediaFile.toDeletableFile(): File {
        val original = path
        return object : File(original) {
            override fun getPath(): String = original
            override fun getAbsolutePath(): String = original
        }
    }

    fun onFilesRemovedExternally(removedPaths: Collection<String>) {
        val removedSet = removedPaths.toSet()
        if (removedSet.isEmpty()) return
        val result = _state.value.result ?: return
        val removedFiles = result.groups.flatMap { it.files }.filter { it.path in removedSet }
        refreshStoredCounts(removedFiles.mapNotNullTo(mutableSetOf()) { resolveResourceForFile(it)?.id })
        viewModelScope.launch(ioDispatcher) {
            removedFiles.forEach { hashRepository.deleteHashEntry(it) }
            _state.update { current ->
                val updatedResult = current.result?.let { oldResult ->
                    val updatedGroups = oldResult.groups.mapNotNull { group ->
                        val remaining = group.files.filter { it.path !in removedSet }
                        if (remaining.size >= 2) group.copy(files = remaining) else null
                    }
                    oldResult.copy(
                        groups = updatedGroups,
                        totalWastedBytes = updatedGroups.sumOf { it.fileSize * (it.files.size - 1) },
                    )
                }
                current.copy(
                    result = updatedResult,
                    selectedFilePaths = current.selectedFilePaths - removedSet,
                )
            }
        }
    }

    fun deleteFile(file: MediaFile, group: DuplicateGroup) {
        viewModelScope.launch(ioDispatcher) {
            try {
                var inSystemTrash = false
                val confirmed = deleteWithConsent(
                    listOf(file.toDeletableFile()),
                    onSystemTrash = { inSystemTrash = true },
                ) { consentGate.ask(it) }
                if (file.path !in confirmed) {
                    Timber.w("DuplicatesViewModel: deleteFile not confirmed for ${file.path}")
                    _events.send(DuplicatesEvent.ShowError(context.getString(R.string.delete_failed)))
                    return@launch
                }
                hashRepository.deleteHashEntry(file)
                recordDeletedFiles(listOf(file))
                // Remove file from result in memory
                _state.update { current ->
                    val updatedResult = current.result?.let { result ->
                        val updatedGroups = result.groups.mapNotNull { g ->
                            if (g.fullHash == group.fullHash) {
                                val remaining = g.files.filter { it.path != file.path }
                                if (remaining.size >= 2) g.copy(files = remaining) else null
                            } else g
                        }
                        result.copy(
                            groups = updatedGroups,
                            totalWastedBytes = updatedGroups.sumOf { it.fileSize * (it.files.size - 1) }
                        )
                    }
                    current.copy(result = updatedResult, selectedFilePaths = current.selectedFilePaths - file.path)
                }
                _events.send(DuplicatesEvent.FileDeleted(file.path, inSystemTrash))
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.e(e, "DuplicatesViewModel: deleteFile failed for ${file.path}")
                _events.send(DuplicatesEvent.ShowError(context.getString(R.string.delete_failed)))
            }
        }
    }

    private fun recordDeletedFiles(files: Collection<MediaFile>) {
        val touched = mutableSetOf<Long>()
        files.forEach { file ->
            val resource = resolveResourceForFile(file) ?: return@forEach
            mutationRecorder.recordDelete(resource.id, file.path, resource.type)
            touched += resource.id
        }
        refreshStoredCounts(touched)
    }

    // The main list shows the stored count and no browser recounts it from here. The application scope
    // outlives this screen, which closes as soon as a batch delete is confirmed.
    private fun refreshStoredCounts(resourceIds: Set<Long>) {
        if (resourceIds.isEmpty()) return
        applicationScope.launch(ioDispatcher) { refreshResourceFileCounts(resourceIds) }
    }

    private fun resolveResourceForFile(file: MediaFile): MediaResource? {
        val current = _state.value
        val resourcesById = current.availableResources.associateBy { it.id }
        val selected = current.availableResources.filter { it.id in current.selectedResourceIds }
        return file.resourceId?.let { resourcesById[it] }
            ?: selected.singleOrNull()
            ?: selected
                .filter { it.path.isNotEmpty() && file.path.startsWith(it.path) }
                .maxByOrNull { it.path.length }
            ?: current.pinnedResourceId?.let { resourcesById[it] }
    }
}
