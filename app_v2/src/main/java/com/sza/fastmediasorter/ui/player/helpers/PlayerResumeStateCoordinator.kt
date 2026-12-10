package com.sza.fastmediasorter.ui.player.helpers

import com.sza.fastmediasorter.core.util.errorUnlessCancellation
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.ResumeState
import com.sza.fastmediasorter.domain.model.ScreenType
import com.sza.fastmediasorter.domain.usecase.ClearResumeStateUseCase
import com.sza.fastmediasorter.domain.usecase.SaveResumeStateUseCase
import com.sza.fastmediasorter.ui.player.PlayerViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Coordinates saving and clearing [ResumeState] for a [PlayerViewModel] instance.
 *
 * Ensures an explicit exit ([clear]) marks [isExplicitlyExiting], waits for any in-flight save,
 * and completes inside [NonCancellable] so `onPause` / `viewModelScope` teardown never resurrects
 * stale resume state.
 */
class PlayerResumeStateCoordinator(
    private val scope: CoroutineScope,
    private val windowId: String,
    private val resourceId: Long,
    private val clearResumeStateUseCase: ClearResumeStateUseCase,
    private val saveResumeStateUseCase: SaveResumeStateUseCase,
) {
    @Volatile
    private var isExplicitlyExiting = false
    private var saveJob: Job? = null

    fun clear() {
        val pendingSave = saveJob
        isExplicitlyExiting = true
        scope.launch {
            // NonCancellable: clear must outlive scope cancel and wait for any in-flight save.
            withContext(NonCancellable) {
                pendingSave?.join()
                Timber.d("PlayerResumeState: clear - explicit player exit")
                runCatching { clearResumeStateUseCase(windowId) }
                    .onFailure { it.errorUnlessCancellation("PlayerResumeState: Failed to clear resume state") }
            }
        }
    }

    fun save(currentState: PlayerViewModel.PlayerState) {
        val resumeState = buildResumeState(currentState) ?: return
        saveJob = scope.launch {
            runCatching {
                withContext(NonCancellable) {
                    if (!isExplicitlyExiting) saveResumeStateUseCase(windowId, resumeState)
                }
            }.onFailure { it.errorUnlessCancellation("PlayerResumeState: Failed to save resume state") }
        }
    }

    private fun buildResumeState(currentState: PlayerViewModel.PlayerState): ResumeState? {
        if (isExplicitlyExiting) return null
        val currentFile = currentState.currentFile?.takeIf {
            it.type == MediaType.AUDIO || it.type == MediaType.VIDEO
        }
        val resource = currentState.resource
        return if (currentFile != null && resource != null) {
            ResumeState(
                filePath = currentFile.path,
                resourceId = resourceId,
                currentFolderPath = null,
                screenType = ScreenType.PLAYER,
                sortMode = resource.sortMode,
                isPlaying = !currentState.isPaused,
                isSlideshowEnabled = currentState.isSlideShowActive,
                mediaType = currentFile.type,
                savedAt = System.currentTimeMillis(),
            )
        } else {
            null
        }
    }
}
