package com.sza.fastmediasorter.ui.browse.managers

import android.content.Context
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.model.DisplayMode
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.usecase.AddResourceAsDestinationUseCase
import com.sza.fastmediasorter.domain.usecase.ClearResumeStateUseCase
import com.sza.fastmediasorter.domain.usecase.FavoritesUseCase
import com.sza.fastmediasorter.domain.usecase.GetResourcesUseCase
import com.sza.fastmediasorter.domain.usecase.UpdateResourceUseCase
import com.sza.fastmediasorter.ui.browse.BrowseEvent
import com.sza.fastmediasorter.ui.browse.BrowseState
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext

/**
 * Manages resource and file state persistence in the Browse screen:
 * - Optimistic favorite toggle with DB rollback on failure ([toggleFavorite]).
 * - Persist last viewed file path ([saveLastViewedFile]).
 * - Persist scroll position ([saveScrollPosition]).
 * - Clear resume state on explicit exit ([clearResumeState]).
 * - Refresh resource metadata (name/sort/display) without file reload ([refreshResourceMetadata]).
 * - Register current resource as a Quick Sort destination ([addCurrentResourceAsDestination]).
 *
 * Extracted from BrowseViewModel (Wave 1 decomposition - IV.1).
 */
class BrowseResourceStateManager(
    private val context: Context,
    private val favoritesUseCase: FavoritesUseCase,
    private val updateResourceUseCase: UpdateResourceUseCase,
    private val getResourcesUseCase: GetResourcesUseCase,
    private val addResourceAsDestinationUseCase: AddResourceAsDestinationUseCase,
    private val clearResumeStateUseCase: ClearResumeStateUseCase,
    private val windowIdProvider: () -> String,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val exceptionHandler: CoroutineContext,
    private val stateFlow: StateFlow<BrowseState>,
    private val updateState: ((BrowseState) -> BrowseState) -> Unit,
    private val sendEvent: (BrowseEvent) -> Unit,
    private val resourceId: Long
) {
    private val isEnablingSubfolders = AtomicBoolean(false)
    // ── Public API ────────────────────────────────────────────────────────────

    /**
     * Optimistically toggle [file]'s favorite flag in the list, then persist to DB.
     * Rolls back the UI change if the DB write fails.
     */
    fun toggleFavorite(file: MediaFile) {
        val resource = stateFlow.value.resource ?: return

        Timber.d(
            "BrowseResourceStateManager.toggleFavorite: '${file.name}', current=${file.isFavorite}, resourceId=${resource.id}"
        )

        val newFavoriteState = !file.isFavorite
        updateState { current ->
            current.copy(
                mediaFiles = current.mediaFiles.map {
                    if (it.path == file.path) it.copy(isFavorite = newFavoriteState) else it
                }
            )
        }

        scope.launch(ioDispatcher + exceptionHandler) {
            try {
                favoritesUseCase.toggleFavorite(file, resource.id)
                val msgRes = if (newFavoriteState) {
                    R.string.browse_added_to_favorites
                } else {
                    R.string.browse_removed_from_favorites
                }
                sendEvent(BrowseEvent.ShowMessage(context.getString(msgRes)))
            } catch (e: Exception) {
                Timber.e(e, "BrowseResourceStateManager.toggleFavorite: failed for ${file.path}")
                updateState { current ->
                    current.copy(
                        mediaFiles = current.mediaFiles.map {
                            if (it.path == file.path) it.copy(isFavorite = !newFavoriteState) else it
                        }
                    )
                }
                sendEvent(BrowseEvent.ShowError(
                    message = context.getString(R.string.error_favorite_status_update_failed)
                ))
            }
        }
    }

    /** Persist [filePath] as the last viewed file for the current resource. */
    fun saveLastViewedFile(filePath: String) {
        val resource = stateFlow.value.resource ?: return
        // S1001: targeted single-column write - a full-entity update from this (possibly stale)
        // in-memory copy clobbers statistics written by BrowseMetadataManager during load.
        updateState { it.copy(resource = it.resource?.copy(lastViewedFile = filePath) ?: it.resource) }
        scope.launch(ioDispatcher + exceptionHandler) {
            updateResourceUseCase.saveLastViewedFile(resource.id, filePath)
            Timber.d("BrowseResourceStateManager: saved lastViewedFile=$filePath for '${resource.name}'")
        }
    }

    /** Persist [position] as the last scroll position for the current resource. */
    fun saveScrollPosition(position: Int) {
        val resource = stateFlow.value.resource ?: return
        // S1001: targeted single-column write - fires on every onPause; see saveLastViewedFile.
        updateState { it.copy(resource = it.resource?.copy(lastScrollPosition = position) ?: it.resource) }
        scope.launch(ioDispatcher + exceptionHandler) {
            withContext(NonCancellable) {
                updateResourceUseCase.saveScrollPosition(resource.id, position)
                Timber.d("BrowseResourceStateManager: saved lastScrollPosition=$position for '${resource.name}'")
            }
        }
    }

    /** Clear the resume state when the user explicitly exits the browser or switches resource. */
    fun clearResumeState() {
        scope.launch {
            Timber.d("BrowseResourceStateManager: clearResumeState")
            clearResumeStateUseCase(windowIdProvider())
        }
    }

    /**
     * Reload resource record from DB and update state (name, sortMode, displayMode).
     * Does NOT reload the file list - only updates the resource metadata.
     */
    fun refreshResourceMetadata() {
        scope.launch(ioDispatcher) {
            Timber.i("BrowseResourceStateManager.refreshResourceMetadata: loading resource $resourceId from DB")
            val updatedResource = getResourcesUseCase.getById(resourceId)
            if (updatedResource != null) {
                val effectiveResource = if (updatedResource.isAudioOnly() &&
                    updatedResource.displayMode != DisplayMode.LIST
                ) {
                    updatedResource.copy(displayMode = DisplayMode.LIST)
                } else {
                    updatedResource
                }
                withContext(Dispatchers.Main) {
                    Timber.i("BrowseResourceStateManager.refreshResourceMetadata: '${effectiveResource.name}', sortMode=${effectiveResource.sortMode}")
                    updateState {
                        it.copy(
                            resource = effectiveResource,
                            sortMode = effectiveResource.sortMode,
                            displayMode = effectiveResource.displayMode
                        )
                    }
                }
                if (effectiveResource != updatedResource) {
                    updateResourceUseCase(effectiveResource)
                }
            } else {
                Timber.e("BrowseResourceStateManager.refreshResourceMetadata: resource $resourceId not found")
            }
        }
    }

    /**
     * Register the current resource as a Quick Sort destination.
     * Fires [BrowseEvent.ResourceAddedAsDestination] on success or [BrowseEvent.ShowError] on failure.
     */
    fun addCurrentResourceAsDestination() {
        val resource = stateFlow.value.resource ?: return
        scope.launch {
            val result = withContext(ioDispatcher) { addResourceAsDestinationUseCase(resource) }
            result.onSuccess {
                sendEvent(BrowseEvent.ResourceAddedAsDestination(resource.id))
            }.onFailure { e ->
                sendEvent(BrowseEvent.ShowError(
                    message = context.getString(R.string.error_add_destination_failed)
                ))
            }
        }
    }

    /**
     * Enable `scanSubdirectories` on the current resource, persist to DB, update state,
     * and trigger a file reload.
     */
    fun enableScanSubdirectoriesAndReload(onReload: () -> Unit) {
        val currentInState = stateFlow.value.resource ?: return
        if (currentInState.scanSubdirectories || !isEnablingSubfolders.compareAndSet(false, true)) return

        scope.launch(ioDispatcher + exceptionHandler) {
            try {
                val latestResource = getResourcesUseCase.getById(resourceId) ?: currentInState
                if (latestResource.scanSubdirectories) {
                    withContext(Dispatchers.Main) {
                        updateState { it.copy(resource = latestResource) }
                        onReload()
                    }
                } else {
                    val updatedResource = latestResource.copy(scanSubdirectories = true)
                    val result = updateResourceUseCase(updatedResource)
                    withContext(Dispatchers.Main) {
                        result.onSuccess {
                            Timber.i(
                                "BrowseResourceStateManager: enabled scanSubdirectories for '${updatedResource.name}'"
                            )
                            updateState { it.copy(resource = updatedResource) }
                            onReload()
                        }.onFailure { e ->
                            Timber.e(e, "BrowseResourceStateManager: failed to enable scanSubdirectories")
                            sendEvent(
                                BrowseEvent.ShowError(
                                    message = context.getString(R.string.error_operation_failed)
                                )
                            )
                        }
                    }
                }
            } finally {
                isEnablingSubfolders.set(false)
            }
        }
    }
}
