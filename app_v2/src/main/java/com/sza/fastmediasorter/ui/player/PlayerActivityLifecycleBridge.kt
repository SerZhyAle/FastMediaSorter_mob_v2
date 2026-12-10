package com.sza.fastmediasorter.ui.player

import android.content.Intent
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.sza.fastmediasorter.data.model.DeviceProfileType
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.utils.collectOnLifecycle
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Lifecycle method bodies (observeData, onPause, onResumeWithViews) for [PlayerActivity]. Extracted to keep the host class under the 1000-LOC budget. */
internal class PlayerActivityLifecycleBridge(private val activity: PlayerActivity) {

    fun observeData() {
        activity.observerManager = PlayerObserverManager(activity, activity.playerHostFactory.settingsRepository)
        activity.observerManager.startObserving()
        activity.collectOnLifecycle(
            activity.playerHostFactory.deviceProfileRepository.getCurrentProfile()
                .map { it.type == DeviceProfileType.TV_MEDIA_BOX }
                .distinctUntilChanged()
        ) { tvProfile ->
            if (activity.isTvProfile != tvProfile) {
                activity.isTvProfile = tvProfile
                if (activity.isCommandPanelControllerReady()) {
                    activity.commandPanelController.notifyTvModeChanged()
                }
            }
        }
        activity.lifecycleScope.launch {
            activity.lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
                activity.viewModel.state
                    .map { it.currentFile?.type }
                    .distinctUntilChanged()
                    .collect { type ->
                        val isAudioOrVideo = type == MediaType.AUDIO || type == MediaType.VIDEO
                        activity.blackScreenOverlayManager.onFileTypeChanged(isAudioOrVideo)
                    }
            }
        }
        // S0213 Pillar C: surface a one-shot snackbar with "Close player" CTA on memory FAIL.
        activity.lifecycleScope.launch {
            activity.lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
                activity.memoryDegradationSignal.events.collect { event ->
                    if (activity.memoryAlertShownInSessionAccess) return@collect
                    activity.memoryAlertShownInSessionAccess = true
                    activity.dialogAndUiStateManager.showMemoryDegradationSnackbar {
                        timber.log.Timber.i("user closed player from memory alert; event=$event")
                        activity.finish()
                    }
                }
            }
        }
    }

    fun onPause() {
        activity.lifecycleManager.onPause()
        // S0289: propagate parent resource id back so a future onActivityResult-based MainActivity can restore focus to the launched item.
        val currentResourceId = activity.viewModel.state.value.resourceId
        if (currentResourceId > 0L && activity.isFinishing) {
            activity.setResult(android.app.Activity.RESULT_OK,
                Intent().putExtra(PlayerActivity.EXTRA_LAST_PLAYED_RESOURCE_ID, currentResourceId))
        }
        val serviceAudioActiveOnPause = activity.isMediaLoaderManagerInitialized && activity.mediaLoaderManager.isServiceAudioActive
        if (serviceAudioActiveOnPause) {
            activity.activityBinding.playerView.player = null
        } else {
            // Restore playback only when this lifecycle transition paused it.
            activity.wasToggledPausedByLifecycle = !activity.viewModel.state.value.isPaused
            if (activity.wasToggledPausedByLifecycle) {
                activity.viewModel.setPaused(true)
            }
            // When finishing, release ExoPlayer from PlayerView Surface immediately. Without this CCodec keeps the Surface alive across ATMS window transition (permanent black screen on back press for non-service audio/video). serviceAudioActiveOnPause branch already does this.
            if (activity.isFinishing) activity.activityBinding.playerView.player = null
        }
        // S0893: audioEmptyStateController now self-registers as a DefaultLifecycleObserver on
        // activity.lifecycle, so onPause() dispatches automatically - the explicit call here would
        // double-invoke it.
        activity.lifecycleManager.saveCurrentPlaybackPosition()
        // S1140: symmetric to onResumeWithViews -> nowPlayingManager.onStart(); detach the mini
        // bar's live player listener so it does not update off-screen.
        activity.nowPlayingManager?.onStop()
        // S0021: stop FPS meter when activity loses foreground; overlay hides via updatePlayerFpsOverlay().
        activity.playerFpsMeter.stop()
        activity.activityBinding.tvPlayerFpsOverlay.isVisible = false
    }

    fun onResumeWithViews() {
        activity.lifecycleManager.onResume()
        // Restore playback paused by the lifecycle without changing a manual pause.
        if (activity.wasToggledPausedByLifecycle) {
            activity.wasToggledPausedByLifecycle = false
            activity.viewModel.setPaused(false)
        }
        // S0162: re-apply orientation on resume (re-reads OS auto-rotate state - ADR-1).
        val rs = activity.viewModel.state.value
        activity.screenRotationManager.apply(activity, rs.effectiveFollowSystemRotation, rs.playerRotationSensorEnabled, activity.hasAccelerometer)
        // S0893: audioEmptyStateController now self-registers as a DefaultLifecycleObserver on
        // activity.lifecycle, so onResume() dispatches automatically - the explicit call here would
        // double-invoke it.
        activity.nowPlayingManager?.onStart(
            activity.viewModel.state.value.currentFile?.type,
            activity.viewModel.state.value.showNowPlayingPanel,
        )
        if (activity.isMediaLoaderManagerInitialized) activity.mediaLoaderManager.reattachServicePlayerToView()
        // S0021: start collecting FPS once per Activity lifetime; reconcile visibility.
        if (!activity.playerFpsCollectorStartedAccess) {
            activity.playerFpsCollectorStartedAccess = true
            activity.collectOnLifecycle(activity.playerFpsMeter.fps) { fps ->
                activity.activityBinding.tvPlayerFpsOverlay.text = "$fps fps"
            }
            activity.collectOnLifecycle(activity.viewModel.settings) { activity.updatePlayerFpsOverlay() }
        }
        activity.updatePlayerFpsOverlay()
    }
}
