package com.sza.fastmediasorter.ui.compare

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.domain.compare.CompareImageRequest
import com.sza.fastmediasorter.domain.compare.ComparePaneSlot
import com.sza.fastmediasorter.domain.compare.ComparePhotoItem
import com.sza.fastmediasorter.domain.compare.ImagePixelSize
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.model.allowsWriteOperations
import com.sza.fastmediasorter.domain.mutation.MutationRecorder
import com.sza.fastmediasorter.domain.usecase.DeletePathPolicy
import com.sza.fastmediasorter.domain.usecase.DeleteWithConsentUseCase
import com.sza.fastmediasorter.domain.usecase.FavoritesUseCase
import com.sza.fastmediasorter.domain.usecase.FileOperationUseCase
import com.sza.fastmediasorter.domain.usecase.GetDestinationsUseCase
import com.sza.fastmediasorter.domain.usecase.GetResourcesUseCase
import com.sza.fastmediasorter.domain.usecase.GetSettingsSnapshotUseCase
import com.sza.fastmediasorter.domain.usecase.ResolveCompareImageRequestUseCase
import com.sza.fastmediasorter.ui.common.ConsentGate
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import timber.log.Timber
import java.io.File
import java.io.IOException
import javax.inject.Inject

data class ComparePaneUiState(
    val slot: ComparePaneSlot,
    val item: ComparePhotoItem? = null,
    val resource: MediaResource? = null,
    val imageRequest: CompareImageRequest? = null,
    val filePixelSize: ImagePixelSize? = null,
    val isLoading: Boolean = false,
    val hasError: Boolean = false,
    val loadVersion: Int = 0,
    val isWritable: Boolean = false,
) {
    // The file's header wins: a listing may carry no size, or the stored one of a turned photo.
    val effectiveWidth: Int?
        get() = filePixelSize?.width ?: item?.width?.takeIf { it > 0 }

    val effectiveHeight: Int?
        get() = filePixelSize?.height ?: item?.height?.takeIf { it > 0 }
}

data class PhotoCompareUiState(
    val firstPane: ComparePaneUiState = ComparePaneUiState(ComparePaneSlot.FIRST),
    val secondPane: ComparePaneUiState = ComparePaneUiState(ComparePaneSlot.SECOND),
    val syncZoomEnabled: Boolean = true,
    val allowDelete: Boolean = true,
    val enableMoving: Boolean = true,
    val confirmDelete: Boolean = true,
    val useTrash: Boolean = true,
    val overwriteFiles: Boolean = false,
    val showDetailedErrors: Boolean = false,
    val isActionBusy: Boolean = false,
    val removedPaths: List<String> = emptyList(),
) {
    fun pane(slot: ComparePaneSlot): ComparePaneUiState =
        if (slot == ComparePaneSlot.FIRST) firstPane else secondPane
}

sealed class PhotoCompareEvent {
    data class ShowMessage(val messageResId: Int) : PhotoCompareEvent()
    data class FinishWithResult(
        val winnerPath: String?,
        val removedPaths: List<String>,
        val toastResId: Int? = null,
    ) : PhotoCompareEvent()
    data class OpenMoveDialog(
        val slot: ComparePaneSlot,
        val item: ComparePhotoItem,
        val sourceResource: MediaResource?,
    ) : PhotoCompareEvent()
    data class RequestDeleteConfirm(
        val slot: ComparePaneSlot,
        val item: ComparePhotoItem,
        val softDelete: Boolean,
    ) : PhotoCompareEvent()
}

@HiltViewModel
class PhotoCompareViewModel @Inject constructor(
    private val getResourcesUseCase: GetResourcesUseCase,
    private val getSettingsSnapshotUseCase: GetSettingsSnapshotUseCase,
    private val favoritesUseCase: FavoritesUseCase,
    private val deleteWithConsent: DeleteWithConsentUseCase,
    val fileOperationUseCase: FileOperationUseCase,
    val getDestinationsUseCase: GetDestinationsUseCase,
    private val resolveCompareImageRequestUseCase: ResolveCompareImageRequestUseCase,
    private val mutationRecorder: MutationRecorder,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) : ViewModel() {

    private val _state = MutableStateFlow(PhotoCompareUiState())
    val state: StateFlow<PhotoCompareUiState> = _state.asStateFlow()

    private val _events = Channel<PhotoCompareEvent>(Channel.BUFFERED)
    val events: Flow<PhotoCompareEvent> = _events.receiveAsFlow()

    val consentGate = ConsentGate()

    private var initialized = false

    private val backgroundErrorHandler = CoroutineExceptionHandler { _, throwable ->
        Timber.e(throwable, "PhotoCompareViewModel: unexpected background failure")
        _state.update { it.copy(isActionBusy = false) }
    }

    fun initialize(first: ComparePhotoItem, second: ComparePhotoItem) {
        if (initialized) return
        initialized = true
        _state.update { current ->
            current.copy(
                firstPane = current.firstPane.copy(item = first, isLoading = true, hasError = false),
                secondPane = current.secondPane.copy(item = second, isLoading = true, hasError = false),
            )
        }
        viewModelScope.launch(ioDispatcher + backgroundErrorHandler) {
            loadInitialMetadata(first, second)
        }
    }

    fun toggleSyncZoom() {
        val nextEnabled = !_state.value.syncZoomEnabled
        _state.update { it.copy(syncZoomEnabled = nextEnabled) }
        viewModelScope.launch {
            val resId = if (nextEnabled) R.string.compare_sync_zoom_on else R.string.compare_sync_zoom_off
            _events.send(PhotoCompareEvent.ShowMessage(resId))
        }
    }

    fun retryPane(slot: ComparePaneSlot) {
        val item = _state.value.pane(slot).item ?: return
        viewModelScope.launch(ioDispatcher) {
            resolvePaneRequest(slot, item, incrementVersion = true)
        }
    }

    fun onPaneLoadStarted(slot: ComparePaneSlot) {
        updatePane(slot) { it.copy(isLoading = true, hasError = false) }
    }

    fun onPaneLoaded(slot: ComparePaneSlot) {
        updatePane(slot) { it.copy(isLoading = false, hasError = false) }
        val request = _state.value.pane(slot).imageRequest ?: return
        viewModelScope.launch(ioDispatcher + backgroundErrorHandler) {
            val size = resolveCompareImageRequestUseCase.readPixelSize(request) ?: return@launch
            updatePane(slot) { it.copy(filePixelSize = size) }
        }
    }

    fun onPaneLoadFailed(slot: ComparePaneSlot) {
        updatePane(slot) { it.copy(isLoading = false, hasError = true) }
    }

    fun keepPane(slot: ComparePaneSlot) {
        val winner = _state.value.pane(slot).item ?: return
        viewModelScope.launch {
            _events.send(
                PhotoCompareEvent.FinishWithResult(
                    winnerPath = winner.path,
                    removedPaths = _state.value.removedPaths,
                    toastResId = R.string.compare_kept_toast,
                )
            )
        }
    }

    fun toggleFavorite(slot: ComparePaneSlot) {
        val pane = _state.value.pane(slot)
        val item = pane.item ?: return
        viewModelScope.launch(ioDispatcher + backgroundErrorHandler) {
            try {
                val resourceId = item.resourceId ?: pane.resource?.id ?: DEFAULT_RESOURCE_ID
                favoritesUseCase.toggleFavorite(item.toMediaFile(), resourceId)
                val updatedFavorite = favoritesUseCase.isFavoriteSync(item.path)
                updatePane(slot) { current ->
                    current.copy(item = current.item?.copy(isFavorite = updatedFavorite))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                Timber.e(e, "PhotoCompareViewModel: toggleFavorite IO failed for %s", item.path)
            } catch (e: IllegalStateException) {
                Timber.e(e, "PhotoCompareViewModel: toggleFavorite state failed for %s", item.path)
            }
        }
    }

    fun requestMove(slot: ComparePaneSlot) {
        val current = _state.value
        val pane = current.pane(slot)
        val item = pane.item
        if (item == null || !canPerformMove(current, pane)) return
        viewModelScope.launch {
            _events.send(PhotoCompareEvent.OpenMoveDialog(slot, item, pane.resource))
        }
    }

    fun onMoveCompleted(
        slot: ComparePaneSlot,
        destinationResource: MediaResource?,
        movedDestinationPath: String?,
    ) {
        val current = _state.value
        val pane = current.pane(slot)
        val item = pane.item ?: return
        val srcResourceId = pane.resource?.id ?: item.resourceId
        if (srcResourceId != null && destinationResource != null) {
            val srcType = pane.resource?.type ?: inferResourceType(item.path)
            mutationRecorder.recordMove(
                srcResourceId = srcResourceId,
                srcResourceType = srcType,
                srcRawPath = item.path,
                dstResourceId = destinationResource.id,
                dstResourceType = destinationResource.type,
                dstRawPath = movedDestinationPath ?: destinationResource.path,
            )
        }
        val survivor = otherPane(slot).item
        val updatedRemoved = (current.removedPaths + item.path).distinct()
        _state.update { it.copy(removedPaths = updatedRemoved) }
        viewModelScope.launch {
            _events.send(
                PhotoCompareEvent.FinishWithResult(
                    winnerPath = survivor?.path,
                    removedPaths = updatedRemoved,
                    toastResId = R.string.compare_moved_toast,
                )
            )
        }
    }

    fun requestDelete(slot: ComparePaneSlot) {
        val current = _state.value
        val pane = current.pane(slot)
        val item = pane.item
        if (item == null || !canPerformDelete(current, pane)) return
        val softDelete = current.useTrash && DeletePathPolicy.canUseSoftDelete(listOf(item.path))
        viewModelScope.launch(backgroundErrorHandler) {
            // Android asks about another app's photo by itself; asking here too puts the same question twice.
            if (deleteWithConsent.isAskedBySystem(listOf(toProtocolFile(item.path)))) {
                confirmDeletePane(slot)
            } else {
                _events.send(PhotoCompareEvent.RequestDeleteConfirm(slot, item, softDelete))
            }
        }
    }

    fun confirmDeletePane(slot: ComparePaneSlot) {
        val current = _state.value
        val pane = current.pane(slot)
        val item = pane.item
        if (current.isActionBusy || item == null) return
        _state.update { it.copy(isActionBusy = true) }
        viewModelScope.launch(ioDispatcher + backgroundErrorHandler) {
            executeDelete(slot, pane, item)
        }
    }

    private suspend fun executeDelete(
        slot: ComparePaneSlot,
        pane: ComparePaneUiState,
        item: ComparePhotoItem,
    ) {
        try {
            var inSystemTrash = false
            val gone = deleteWithConsent(
                listOf(toProtocolFile(item.path)),
                onSystemTrash = { inSystemTrash = true },
            ) { consentGate.ask(it) }
            if (item.path !in gone) {
                _state.update { it.copy(isActionBusy = false) }
                _events.send(PhotoCompareEvent.ShowMessage(R.string.delete_failed))
                return
            }
            val srcResourceId = pane.resource?.id ?: item.resourceId
            if (srcResourceId != null) {
                val srcType = pane.resource?.type ?: inferResourceType(item.path)
                mutationRecorder.recordDelete(srcResourceId, item.path, srcType)
            }
            val survivor = otherPane(slot).item
            val updatedRemoved = (_state.value.removedPaths + item.path).distinct()
            _state.update { it.copy(isActionBusy = false, removedPaths = updatedRemoved) }
            _events.send(
                PhotoCompareEvent.FinishWithResult(
                    winnerPath = survivor?.path,
                    removedPaths = updatedRemoved,
                    toastResId = if (inSystemTrash) {
                        R.string.delete_moved_to_system_trash
                    } else {
                        R.string.compare_deleted_toast
                    },
                )
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            handleDeleteFailure(item.path, e)
        } catch (e: SecurityException) {
            handleDeleteFailure(item.path, e)
        } catch (e: IllegalStateException) {
            handleDeleteFailure(item.path, e)
        }
    }

    private suspend fun handleDeleteFailure(path: String, error: Throwable) {
        Timber.e(error, "PhotoCompareViewModel: delete failed for %s", path)
        _state.update { it.copy(isActionBusy = false) }
        _events.send(PhotoCompareEvent.ShowMessage(R.string.delete_failed))
    }

    private suspend fun loadInitialMetadata(first: ComparePhotoItem, second: ComparePhotoItem) {
        try {
            val settings = getSettingsSnapshotUseCase()
            val favoritesMap = favoritesUseCase.getFavoritesForPaths(listOf(first.path, second.path))
            val firstResource = first.resourceId?.let { getResourcesUseCase.getById(it) }
            val secondResource = second.resourceId?.let { getResourcesUseCase.getById(it) }
            val firstUpdated = first.copy(isFavorite = favoritesMap[first.path] ?: first.isFavorite)
            val secondUpdated = second.copy(isFavorite = favoritesMap[second.path] ?: second.isFavorite)
            _state.update { current ->
                current.copy(
                    allowDelete = settings.allowDelete,
                    enableMoving = settings.enableMoving,
                    confirmDelete = settings.confirmDelete,
                    useTrash = settings.useTrash,
                    overwriteFiles = settings.overwriteOnMove,
                    showDetailedErrors = settings.showDetailedErrors,
                    firstPane = current.firstPane.copy(
                        item = firstUpdated,
                        resource = firstResource,
                        isWritable = isPaneWritable(firstUpdated, firstResource),
                    ),
                    secondPane = current.secondPane.copy(
                        item = secondUpdated,
                        resource = secondResource,
                        isWritable = isPaneWritable(secondUpdated, secondResource),
                    ),
                )
            }
            resolvePaneRequest(ComparePaneSlot.FIRST, firstUpdated, incrementVersion = true)
            resolvePaneRequest(ComparePaneSlot.SECOND, secondUpdated, incrementVersion = true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            markBothPanesFailed(e)
        } catch (e: IllegalStateException) {
            markBothPanesFailed(e)
        }
    }

    private fun markBothPanesFailed(error: Throwable) {
        Timber.e(error, "PhotoCompareViewModel: initial load failed")
        updatePane(ComparePaneSlot.FIRST) { it.copy(isLoading = false, hasError = true) }
        updatePane(ComparePaneSlot.SECOND) { it.copy(isLoading = false, hasError = true) }
    }

    private suspend fun resolvePaneRequest(
        slot: ComparePaneSlot,
        item: ComparePhotoItem,
        incrementVersion: Boolean,
    ) {
        try {
            val request = resolveCompareImageRequestUseCase(item)
            updatePane(slot) { pane ->
                pane.copy(
                    imageRequest = request,
                    isLoading = true,
                    hasError = false,
                    loadVersion = if (incrementVersion) pane.loadVersion + 1 else pane.loadVersion,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            markPaneRequestFailed(slot, item.path, e)
        } catch (e: IllegalArgumentException) {
            markPaneRequestFailed(slot, item.path, e)
        } catch (e: IllegalStateException) {
            markPaneRequestFailed(slot, item.path, e)
        }
    }

    private fun markPaneRequestFailed(slot: ComparePaneSlot, path: String, error: Throwable) {
        Timber.e(error, "PhotoCompareViewModel: failed to build image request for %s", path)
        updatePane(slot) { it.copy(isLoading = false, hasError = true) }
    }

    private fun canPerformMove(state: PhotoCompareUiState, pane: ComparePaneUiState): Boolean =
        !state.isActionBusy && state.enableMoving && pane.isWritable

    private fun canPerformDelete(state: PhotoCompareUiState, pane: ComparePaneUiState): Boolean =
        !state.isActionBusy && state.allowDelete && pane.isWritable

    private fun isPaneWritable(item: ComparePhotoItem, resource: MediaResource?): Boolean =
        resource?.allowsWriteOperations() ?: (inferResourceType(item.path) == ResourceType.LOCAL)

    private fun otherPane(slot: ComparePaneSlot): ComparePaneUiState =
        if (slot == ComparePaneSlot.FIRST) _state.value.secondPane else _state.value.firstPane

    private fun updatePane(
        slot: ComparePaneSlot,
        transform: (ComparePaneUiState) -> ComparePaneUiState,
    ) {
        _state.update { current ->
            if (slot == ComparePaneSlot.FIRST) {
                current.copy(firstPane = transform(current.firstPane))
            } else {
                current.copy(secondPane = transform(current.secondPane))
            }
        }
    }

    private fun inferResourceType(path: String): ResourceType = when {
        path.startsWith(CLOUD_SCHEME, ignoreCase = true) -> ResourceType.CLOUD
        path.startsWith(SMB_SCHEME, ignoreCase = true) -> ResourceType.SMB
        path.startsWith(SFTP_SCHEME, ignoreCase = true) -> ResourceType.SFTP
        path.startsWith(FTP_SCHEME, ignoreCase = true) -> ResourceType.FTP
        else -> ResourceType.LOCAL
    }

    companion object {
        private const val DEFAULT_RESOURCE_ID = 0L
        private const val CLOUD_SCHEME = "cloud://"
        private const val SMB_SCHEME = "smb://"
        private const val SFTP_SCHEME = "sftp://"
        private const val FTP_SCHEME = "ftp://"

        // java.io.File collapses "//" in smb://, sftp://, ftp://, cloud://, and content:// paths.
        fun toProtocolFile(originalPath: String): File = object : File(originalPath) {
            override fun getPath(): String = originalPath
            override fun getAbsolutePath(): String = originalPath
        }
    }
}
