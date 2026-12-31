package com.sza.fastmediasorter.ui.player

import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.ui.player.helpers.LoadingSource
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.launch

/**
 * Manages all ViewModel state observation for PlayerActivity.
 * Extracted from PlayerActivity.observeViewModel() + updateUI() to keep the activity slim.
 *
 * Call [startObserving] once from PlayerActivity.observeData().
 */
internal class PlayerObserverManager(
    private val activity: PlayerActivity,
    private val settingsRepository: SettingsRepository
) {
    fun startObserving() {
        val viewModel = activity.viewModel

        activity.lifecycleScope.launch {
            activity.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.state
                        .distinctUntilChangedBy {
                            Triple(
                                // isPaused must participate in UI observation because pause/resume
                                // drives filename overlay re-show logic and several playback affordances.
                                Triple(it.currentIndex, it.currentFile?.path, Pair(it.isSlideShowActive, it.isPaused)),
                                it.showCommandPanel to it.commandChromeHidden,
                                it.currentFile?.isFavorite
                            )
                        }
                        .collect { state ->
                            updateUI(state)
                            if (activity.shouldUseAudioBackgroundManagers(state)) {
                                activity.playerManagerInitializer.ensureAudioBackgroundManagersConfigured()
                                activity.backgroundMusicManager.updateState(state)
                                activity.audioBackgroundPhotosManager.updateState(state)
                            }
                        }
                }

                launch { observeMusicSettings() }

                launch { observeNowPlayingBar() }

                launch {
                    viewModel.loading.collect { isLoading ->
                        val currentType = viewModel.state.value.currentFile?.type
                        // S0704: the reactive file-list driver is now one counted source among many.
                        // PDF/EPUB keep their carve-out on show only (their viewers own the bar for those
                        // types). The hide is unconditional: loading starts before the current file is
                        // known, so a skipped hide left FILE_LIST active and the next coordinator sync
                        // (e.g. a PDF translation result) re-showed a spinner nothing would clear.
                        val isDocument = currentType == MediaType.PDF || currentType == MediaType.EPUB
                        if (!isLoading) {
                            activity.loadingIndicatorCoordinator.hide(LoadingSource.FILE_LIST)
                        } else if (!isDocument) {
                            activity.loadingIndicatorCoordinator.show(LoadingSource.FILE_LIST)
                        }
                    }
                }

                launch {
                    viewModel.events.collect { event ->
                        activity.eventHandler.handleEvent(event)
                    }
                }

                launch {
                    combine(
                        settingsRepository.getSettings().distinctUntilChanged(),
                        viewModel.state.distinctUntilChangedBy { it.resource?.id }
                    ) { settings, state ->
                        activity.currentSettings = settings
                        activity.loadFullSizeImages = settings.loadFullSizeImages
                        activity.nineZoneGridEnabled = settings.nineZoneGridEnabled
                        activity.uiStateCoordinator.syncTouchZonesOverlay(viewModel.state.value, settings)

                        activity.imageLoadingManager.setLetterboxHaloSettings(settings.letterboxHalo)
                        activity.imageLoadingManager.setDynamicBackgroundEnabled(settings.dynamicBackgroundExtension)
                        // currentFile may be null at resource-switch time; updateUI() will correct
                        // PiP visibility once the file type is known.
                        val isAudio = state.currentFile?.type == MediaType.AUDIO
                        activity.pipManager?.setupPipButton(settings.enablePictureInPicture, isAudio)

                        // S0162 / S0439: re-apply orientation when the player follow-OS flag changes
                        // (player rotation is independent of the program-scope flag).
                        activity.screenRotationManager.apply(
                            activity,
                            settings.playerFollowSystemRotation,
                            settings.playerRotationSensorEnabled,
                            activity.hasAccelerometer
                        )
                        activity.commandPanelController.updateRotationToggleIcon(settings.playerRotationSensorEnabled)

                        settings.enableFavorites || state.resource?.id == -100L
                    }.collect { shouldShow ->
                        activity.activityBinding.btnFavorite.isVisible = shouldShow
                    }
                }

                launch {
                    viewModel.state
                        .distinctUntilChangedBy { it.imageEditMode }
                        .collect { state ->
                            activity.immersiveModeManager.apply(state.imageEditMode)
                        }
                }
            }
        }
    }

    // A split window can change the music settings beside a running slideshow, with no slide change to
    // carry them to the music player.
    private suspend fun observeMusicSettings() {
        activity.viewModel.state
            .distinctUntilChangedBy { it.enableSlideshowBackgroundMusic to it.slideshowMusicResourceId }
            .collect { state ->
                if (activity.areAudioBackgroundManagersConfigured || activity.shouldUseAudioBackgroundManagers(state)) {
                    activity.playerManagerInitializer.ensureAudioBackgroundManagersConfigured()
                    activity.backgroundMusicManager.updateState(state)
                }
            }
    }

    // Its own collector: the setting arrives apart from the file list and is not part of the
    // main UI key above.
    private suspend fun observeNowPlayingBar() {
        activity.viewModel.state
            .distinctUntilChangedBy { it.currentFile?.type to it.showNowPlayingPanel }
            .collect { state ->
                activity.nowPlayingManager?.onContentChanged(state.currentFile?.type, state.showNowPlayingPanel)
            }
    }

    fun updateUI(state: PlayerViewModel.PlayerState) {
        // S0358: apply the saved/override per-resource playback order as a side effect (this also
        // flips the order button to Shuffle for "Play random"). It must NOT gate the rest of this
        // pass: the previous early `return` skipped uiStateCoordinator.updateUI() - and thus the
        // media-display call - on the first loaded-file emission, and the assumed re-entry never
        // arrived because setPlaybackOrderMode() only mutates playbackOrderMode, which is absent
        // from the state collector's distinctUntilChangedBy key, so the follow-up emission was
        // deduped away and the track was never handed to the player (audio played silently).
        activity.syncPlaybackOrderForCurrentResource(state)
        activity.uiStateCoordinator.updateUI(state)
        activity.slideshowControlsOverlayManager.render(state)
        val isAudio = state.currentFile?.type == MediaType.AUDIO
        if (!isAudio) {
            activity.sleepTimerManager?.stopVinylAnimation()
        }
        // Re-evaluate PiP button on every file change - audio files must not show PiP.
        activity.pipManager?.setupPipButton(
            activity.currentSettings?.enablePictureInPicture == true,
            isAudio
        )
        if (activity.audioSlideshowPhotoModeManager.isActive) {
            activity.audioSlideshowPhotoModeManager.enforceUI()
        }
        syncDrawOverlayIfAwaitingFile(state)
    }

    private fun syncDrawOverlayIfAwaitingFile(state: PlayerViewModel.PlayerState) {
        if (state.currentFile == null || !activity.isDrawOverlayManagerReady) return
        val drawManager = activity.imageDrawOverlayManager
        if (drawManager.isDrawModeActive && drawManager.currentFile == null) {
            activity.syncDrawOverlayCurrentFile()
        }
    }
}
