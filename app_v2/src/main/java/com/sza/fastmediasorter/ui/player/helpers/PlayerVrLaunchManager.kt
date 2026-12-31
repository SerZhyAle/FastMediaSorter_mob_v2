package com.sza.fastmediasorter.ui.player.helpers

import android.net.Uri
import android.view.View
import android.widget.FrameLayout
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.C
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.util.errorUnlessCancellation
import com.sza.fastmediasorter.core.xr.StartVrPlaybackUseCase
import com.sza.fastmediasorter.core.xr.VrLaunchDeliveryMode
import com.sza.fastmediasorter.core.xr.VrLaunchMode
import com.sza.fastmediasorter.core.xr.VrLaunchPayloadHolder
import com.sza.fastmediasorter.core.xr.VrLaunchPlaylistFactory
import com.sza.fastmediasorter.core.xr.VrLaunchPoint
import com.sza.fastmediasorter.core.xr.VrLaunchSourceKind
import com.sza.fastmediasorter.core.xr.VrLaunchUnavailableReason
import com.sza.fastmediasorter.core.xr.VrMediaType
import com.sza.fastmediasorter.core.xr.VrPanelReturnTarget
import com.sza.fastmediasorter.core.xr.XrDetectionFacade
import com.sza.fastmediasorter.core.xr.XrDetectionState
import com.sza.fastmediasorter.core.xr.toLaunchUriString
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.StereoMode
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.ui.main.MainActivity
import com.sza.fastmediasorter.ui.player.PlayerActivity
import com.sza.fastmediasorter.ui.player.PlayerViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

internal class PlayerVrLaunchManager(
    private val activity: PlayerActivity,
    private val viewModel: PlayerViewModel,
    private val settingsRepository: SettingsRepository,
    private val detectionFacade: XrDetectionFacade,
    private val startVrPlaybackUseCase: StartVrPlaybackUseCase,
    payloadHolder: VrLaunchPayloadHolder,
) {
    private val safeViews = PlayerBindingSafeViews(activity.activityBinding)

    private var latestSurfaceState = SurfaceState()
    private var transientBadgeState: TransientBadgeState? = null
    private var launchJob: Job? = null
    private val returnManager = PlayerVrReturnManager(activity, viewModel, payloadHolder, ::launchFromBadge)

    private val autoEntry = PlayerVrAutoEntry { activity.intent }

    fun bind() {
        safeViews.vrLaunchBadgeContainer.setOnClickListener { launchFromBadge() }
        safeViews.btnVrLaunchPromptOpenSettings.setOnClickListener { dismissPromptAndOpenSettings() }
        safeViews.btnVrLaunchPromptDismiss.setOnClickListener { dismissPrompt() }

        returnManager.consumeReturnIntent()
        returnManager.returnedFilePath?.let(autoEntry::markHandled)
        render()
        observeAutoEntry()

        activity.lifecycleScope.launch {
            activity.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(
                    viewModel.state,
                    detectionFacade.state(),
                    viewModel.settings,
                ) { playerState, detectionState, settings ->
                    buildSurfaceState(playerState, detectionState, settings.vrPlayerEntryPromptDismissed)
                }.collect { surfaceState ->
                    val overflowChanged = latestSurfaceState.overflowEntryVisible != surfaceState.overflowEntryVisible
                    val fileChanged = latestSurfaceState.filePath != surfaceState.filePath
                    latestSurfaceState = surfaceState
                    if (fileChanged) {
                        transientBadgeState = null
                    }
                    render()
                    if (overflowChanged) {
                        activity.commandPanelController.updateCommandAvailability(viewModel.state.value)
                        // S1114: keep the transport-row VR button in sync with XR availability.
                        activity.exoPlayerControlsManager.updateVrEntryButtonVisibility()
                    }
                    surfaceState.filePath?.let(returnManager::onCurrentFile)
                }
            }
        }
    }

    private fun observeAutoEntry() {
        activity.lifecycleScope.launch {
            activity.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(
                    viewModel.state,
                    detectionFacade.state(),
                    viewModel.detectedStereoForFile,
                    viewModel.stereoMode,
                ) { playerState, detectionState, detected, effective ->
                    val file = playerState.currentFile?.takeIf {
                        detectionState == XrDetectionState.AVAILABLE_ENABLED &&
                            !playerState.isSlideShowActive &&
                            it.path == detected.first &&
                            isVrEntryEligible(it)
                    }
                    file?.let { Triple(it.path, detected.second, effective) }
                }.collect { candidate ->
                    if (candidate != null) autoEnter(candidate.first, candidate.second, candidate.third)
                }
            }
        }
    }

    private suspend fun autoEnter(path: String, detected: StereoMode, effective: StereoMode) {
        Timber.d("FMSAND-5933: auto-entry candidate detected=$detected effective=$effective")
        // Read the stored value: the ViewModel's flow starts from the default, which is ON.
        if (!settingsRepository.getSettings().first().vrAutoImmersive) return
        if (autoEntry.claim(path, detected, effective)) launch(VrLaunchPoint.PLAYER_BADGE)
    }

    fun isOverflowEntryVisible(): Boolean = latestSurfaceState.overflowEntryVisible

    fun overlayViewsForAutoHide(): List<View> = buildList {
        val shouldMirrorBadge = latestSurfaceState.badgeVisible || transientBadgeState != null
        if (shouldMirrorBadge) add(safeViews.vrLaunchBadgeContainer)
        if (latestSurfaceState.showPrompt) add(safeViews.vrLaunchPromptCard)
    }

    fun launchFromBadge() {
        launch(VrLaunchPoint.PLAYER_BADGE)
    }

    fun launchFromOverflow() {
        launch(VrLaunchPoint.OVERFLOW_MENU)
    }

    // S1114: VR entry from the transport controls row (reachable in fullscreen video).
    fun launchFromControlsRow() {
        launch(VrLaunchPoint.CONTROLS_ROW)
    }

    fun onVideoPlayerBuilt() = returnManager.onVideoPlayerBuilt()

    fun onImageContentLoaded() = returnManager.onImageContentLoaded()

    private fun launch(source: VrLaunchPoint) {
        if (launchJob?.isActive == true) return
        val currentFile = viewModel.state.value.currentFile ?: return
        if (currentFile.type !in VR_ENTRY_MEDIA_TYPES) return

        launchJob = activity.lifecycleScope.launch {
            transientBadgeState = TransientBadgeState.Preparing
            render()

            val snapshot = captureSnapshot(currentFile)
            val request = try {
                buildStartRequest(currentFile, snapshot, source)
            } catch (error: Throwable) {
                error.errorUnlessCancellation("PlayerVrLaunchManager: failed to prepare launch request")
                transientBadgeState = TransientBadgeState.Error(R.string.player_vr_badge_error_retry)
                render()
                return@launch
            }

            val returnTarget = buildPlayerReturnTarget(currentFile, snapshot)
            when (val result = startVrPlaybackUseCase(request, returnTarget)) {
                StartVrPlaybackUseCase.DispatchResult.Started -> {
                    // S0895: VR playback already dispatched successfully - finishAndRemoveTask()
                    // below must run regardless of this settings write's outcome. This was
                    // previously unguarded: a write failure threw uncaught here, skipping 2D-host
                    // teardown (duplicate playback alongside the already-started VR session) and
                    // crashing the app.
                    try {
                        markPromptDismissed()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Timber.w(e, "PlayerVrLaunchManager: failed to persist prompt-dismissed flag")
                    }
                    activity.finishAndRemoveTask()
                }
                is StartVrPlaybackUseCase.DispatchResult.Unavailable -> {
                    transientBadgeState = TransientBadgeState.Error(
                        badgeErrorMessageFor(result.reason)
                    )
                    render()
                }
                is StartVrPlaybackUseCase.DispatchResult.Failed -> {
                    transientBadgeState = TransientBadgeState.Error(R.string.player_vr_badge_error_retry)
                    render()
                }
            }
        }
    }

    private suspend fun buildStartRequest(
        currentFile: MediaFile,
        snapshot: com.sza.fastmediasorter.core.xr.PlayerStateSnapshot,
        source: VrLaunchPoint,
    ): com.sza.fastmediasorter.core.xr.StartVrPlaybackRequest {
        val mediaType = currentFile.type.toVrMediaType()
        val fileUriString = when (mediaType) {
            VrMediaType.IMAGE -> {
                val localFile = withContext(Dispatchers.IO) {
                    activity.networkFileManager.prepareFileForRead(currentFile)
                }
                Uri.fromFile(localFile).toString()
            }
            VrMediaType.VIDEO,
            VrMediaType.GIF -> currentFile.toLaunchUriString()
        }
        // S1218: a VIDEO-kind channel reaches this player as a MediaFile whose path is its address,
        // so the badge is already visible on a live channel - it just failed validation. Naming the
        // kind is what turns that failure into a launch (strategic §4).
        val isNetworkStream = mediaType == VrMediaType.VIDEO && currentFile.path.isNetworkAddress()
        // S1233: the ordered list the immersive HUD's PREV/NEXT walk - see VrLaunchPlaylistFactory.
        // A live channel has no neighbour to walk to, so it hands over nothing (strategic §6 Q2).
        val (playlist, playlistIndex) = if (isNetworkStream) {
            emptyList<com.sza.fastmediasorter.core.xr.VrPlaylistEntry>() to -1
        } else {
            VrLaunchPlaylistFactory.build(
                files = viewModel.state.value.files,
                current = currentFile,
            )
        }
        return com.sza.fastmediasorter.core.xr.StartVrPlaybackRequest(
            launchMode = VrLaunchMode.FILE_URI,
            fileUriString = fileUriString,
            mediaType = mediaType,
            source = source,
            snapshot = snapshot,
            // launch() removes this player's task, so only the panel return can bring it back.
            deliveryMode = VrLaunchDeliveryMode.LEGACY_PANEL_RETURN,
            playlist = playlist,
            playlistIndex = playlistIndex,
            sourceKind = if (isNetworkStream) {
                VrLaunchSourceKind.NETWORK_STREAM
            } else {
                VrLaunchSourceKind.LOCAL_FILE
            },
            displayTitle = currentFile.name,
            continuation = viewModel.state.value.toVrContinuation(),
        )
    }

    private fun buildPlayerReturnTarget(
        currentFile: MediaFile,
        snapshot: com.sza.fastmediasorter.core.xr.PlayerStateSnapshot,
    ): VrPanelReturnTarget.Player {
        val resourceId = viewModel.state.value.resourceId
        return VrPanelReturnTarget.Player(
            resourceId = resourceId,
            windowId = activity.windowId,
            sourceFilePath = currentFile.path,
            playlistIndex = viewModel.state.value.currentIndex,
            resumeIsPlaying = !viewModel.state.value.isPaused,
            resumeSlideshowEnabled = viewModel.state.value.isSlideShowActive,
            detectedStereoModeName = viewModel.detectedStereoMode.value.name,
            snapshot = snapshot,
            sourcePinProof = viewModel.sourcePinSession.sourcePinProofFor(resourceId),
            fileFilter = viewModel.activeFileFilter,
        )
    }

    private fun captureSnapshot(
        currentFile: MediaFile,
    ): com.sza.fastmediasorter.core.xr.PlayerStateSnapshot {
        val photoRect = activity.activityBinding.photoView.displayRect
        val videoPlayer = activity._videoPlayerManager?.getPlayer()
        return com.sza.fastmediasorter.core.xr.PlayerStateSnapshot(
            fileUriString = currentFile.path,
            playlistIndex = viewModel.state.value.currentIndex,
            videoPositionMs = videoPlayer?.carriedPositionMs() ?: C.TIME_UNSET,
            videoPlaybackSpeed = videoPlayer?.playbackParameters?.speed ?: 1.0f,
            photoZoom = activity.activityBinding.photoView.scale,
            photoPanX = photoRect?.centerX() ?: 0f,
            photoPanY = photoRect?.centerY() ?: 0f,
            commandPanelVisible = activity.activityBinding.topCommandPanel.isVisible,
            fullscreen = !activity.activityBinding.topCommandPanel.isVisible,
            slideshowState = viewModel.state.value.isSlideShowActive.toString(),
            videoIsPlaying = videoPlayer?.isPlaying == true,
            videoVolume = videoPlayer?.volume ?: 1.0f,
        )
    }

    private fun render() {
        val showPrompt = latestSurfaceState.showPrompt && shouldShowBadgeChrome()
        val chromeVisible = shouldShowBadgeChrome()
        val showBadge = when (val transientState = transientBadgeState) {
            null -> latestSurfaceState.badgeVisible && chromeVisible && !showPrompt
            TransientBadgeState.Preparing -> true
            is TransientBadgeState.Error -> latestSurfaceState.eligibleMedia && !showPrompt && chromeVisible
        }

        safeViews.vrLaunchPromptCard.isVisible = showPrompt
        safeViews.vrLaunchPromptCard.isFocusable = showPrompt
        safeViews.vrLaunchPromptCard.isClickable = showPrompt
        safeViews.btnVrLaunchPromptOpenSettings.isFocusable = showPrompt
        safeViews.btnVrLaunchPromptDismiss.isFocusable = showPrompt

        safeViews.vrLaunchBadgeContainer.isVisible = showBadge
        safeViews.vrLaunchBadgeContainer.isFocusable = showBadge
        safeViews.vrLaunchBadgeContainer.isClickable = showBadge
        safeViews.progressVrLaunchBadge.isVisible = transientBadgeState == TransientBadgeState.Preparing
        safeViews.ivVrLaunchBadgeIcon.isVisible = transientBadgeState != TransientBadgeState.Preparing
        safeViews.tvVrLaunchBadgeText.text = when (val transientState = transientBadgeState) {
            null -> activity.getString(R.string.player_vr_badge_label)
            TransientBadgeState.Preparing -> activity.getString(R.string.player_vr_badge_loading)
            is TransientBadgeState.Error -> activity.getString(transientState.messageRes)
        }
        safeViews.vrLaunchBadgeContainer.contentDescription = when (transientBadgeState) {
            TransientBadgeState.Preparing -> activity.getString(R.string.player_vr_badge_loading)
            else -> activity.getString(R.string.player_vr_overflow_open)
        }

        updateOverlayMargins()
    }

    private fun updateOverlayMargins() {
        // Capture the binding once before posting: the Runnable can run after the player Activity
        // is destroyed (binding nulled), and re-reading activity.activityBinding inside it would
        // throw "Binding is only valid between onCreateView and onDestroyView". Reading the
        // already-captured views is harmless on a detached hierarchy (mirrors safeViews).
        val binding = activity.activityBinding
        binding.root.post {
            val defaultTop = activity.resources.getDimensionPixelSize(R.dimen.player_epub_button_margin_top)
            val defaultEnd = activity.resources.getDimensionPixelSize(R.dimen.player_epub_button_margin_end)
            val spacing = activity.resources.getDimensionPixelSize(R.dimen.margin_small)
            val anchors = listOfNotNull(
                binding.tvAnimatedBadge.takeIf { it.isVisible },
                binding.sleepTimerBadge.takeIf { it.isVisible },
                binding.tvPlayerFpsOverlay.takeIf { it.isVisible },
            )
            val top = anchors.fold(defaultTop) { currentTop, view ->
                maxOf(currentTop, view.top + view.height + spacing)
            }
            updateLayoutParams(safeViews.vrLaunchBadgeContainer, top, defaultEnd)
            updateLayoutParams(safeViews.vrLaunchPromptCard, top, defaultEnd)
        }
    }

    private fun updateLayoutParams(view: View, topMargin: Int, endMargin: Int) {
        val params = view.layoutParams as? FrameLayout.LayoutParams ?: return
        if (params.topMargin == topMargin && params.marginEnd == endMargin) return
        params.topMargin = topMargin
        params.marginEnd = endMargin
        view.layoutParams = params
    }

    private fun shouldShowBadgeChrome(): Boolean {
        return activity.activityBinding.topCommandPanel.isVisible ||
            activity.activityBinding.controlsOverlay.isVisible ||
            activity.activityBinding.tvFileNameOverlay.isVisible
    }

    private fun buildSurfaceState(
        playerState: PlayerViewModel.PlayerState,
        detectionState: XrDetectionState,
        promptDismissed: Boolean,
    ): SurfaceState {
        val currentFile = playerState.currentFile
        val eligibleMedia = currentFile?.let(::isVrEntryEligible) == true
        return SurfaceState(
            filePath = currentFile?.path,
            eligibleMedia = eligibleMedia,
            badgeVisible = eligibleMedia && detectionState == XrDetectionState.AVAILABLE_ENABLED,
            overflowEntryVisible = eligibleMedia && detectionState == XrDetectionState.AVAILABLE_ENABLED,
            showPrompt = eligibleMedia &&
                detectionState == XrDetectionState.AVAILABLE_DISABLED_BY_USER &&
                !promptDismissed,
        )
    }

    private suspend fun markPromptDismissed() {
        if (viewModel.settings.value.vrPlayerEntryPromptDismissed) return
        settingsRepository.updateSettings { it.copy(vrPlayerEntryPromptDismissed = true) }
    }

    private fun dismissPrompt() {
        activity.lifecycleScope.launch {
            markPromptDismissed()
        }
    }

    private fun dismissPromptAndOpenSettings() {
        activity.lifecycleScope.launch {
            markPromptDismissed()
            activity.startActivity(
                MainActivity.createReturnToSettingsIntent(activity, 1)
            )
        }
    }

    private fun badgeErrorMessageFor(reason: VrLaunchUnavailableReason): Int {
        return when (reason) {
            VrLaunchUnavailableReason.NotYetSupported -> R.string.player_vr_badge_error_not_supported
            VrLaunchUnavailableReason.DisabledByUser -> R.string.player_vr_prompt_message
            VrLaunchUnavailableReason.NoRuntime,
            VrLaunchUnavailableReason.RuntimeDied,
            VrLaunchUnavailableReason.InvalidUri,
            VrLaunchUnavailableReason.DecoderFailed -> R.string.player_vr_badge_error_retry
        }
    }

    // S1218: http(s) only. An rtsp channel is still a network source, but it never reaches this
    // player through the flat stream path, and calling it LOCAL_FILE here would be a lie the
    // validator would then answer with the wrong refusal.
    private fun String.isNetworkAddress(): Boolean =
        startsWith("http://", ignoreCase = true) || startsWith("https://", ignoreCase = true)

    private fun String.isLocalVrPath(): Boolean =
        startsWith("/") || startsWith("file://") || startsWith("content://")

    private fun isVrEntryEligible(file: MediaFile): Boolean = when (file.type) {
        // Network and cloud images are staged locally via NetworkFileManager.prepareFileForRead.
        MediaType.IMAGE -> true
        MediaType.VIDEO -> file.path.isLocalVrPath() || file.path.isNetworkAddress()
        MediaType.GIF -> file.path.isLocalVrPath()
        else -> false
    }

    private fun MediaType.toVrMediaType(): VrMediaType = when (this) {
        MediaType.IMAGE -> VrMediaType.IMAGE
        MediaType.VIDEO -> VrMediaType.VIDEO
        MediaType.GIF -> VrMediaType.GIF
        else -> error("Unsupported VR launch media type: $this")
    }

    private data class SurfaceState(
        val filePath: String? = null,
        val eligibleMedia: Boolean = false,
        val badgeVisible: Boolean = false,
        val overflowEntryVisible: Boolean = false,
        val showPrompt: Boolean = false,
    )

    private sealed interface TransientBadgeState {
        data object Preparing : TransientBadgeState
        data class Error(val messageRes: Int) : TransientBadgeState
    }

    private companion object {
        val VR_ENTRY_MEDIA_TYPES = setOf(MediaType.VIDEO, MediaType.IMAGE, MediaType.GIF)
    }
}
