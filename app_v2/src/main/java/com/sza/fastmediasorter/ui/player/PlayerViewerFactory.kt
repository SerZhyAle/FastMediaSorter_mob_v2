package com.sza.fastmediasorter.ui.player

import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.sza.fastmediasorter.di.PlayerCloudPlaybackEntryPoint
import com.sza.fastmediasorter.domain.mutation.Mutation
import com.sza.fastmediasorter.ui.player.helpers.EpubViewerManager
import com.sza.fastmediasorter.ui.player.helpers.PdfViewerManager
import com.sza.fastmediasorter.ui.player.helpers.TextViewerManager
import com.sza.fastmediasorter.ui.player.helpers.openCalculatorForSelection
import dagger.hilt.android.EntryPointAccessors
import java.util.UUID

internal class PlayerViewerFactory(private val activity: PlayerActivity) {

    fun createVideoPlayerManager(): VideoPlayerManager {
        return VideoPlayerManager(
            hostDependencies = VideoPlayerHostDependencies(
                context = activity,
                lifecycle = activity.lifecycle,
                playerCallback = com.sza.fastmediasorter.ui.player.callbacks.PlayerPlaybackCallbackImpl(
                    activity = activity,
                    viewModel = activity.viewModel,
                    binding = activity.activityBinding,
                    playerSettingsManagerProvider = { activity.playerSettingsManager },
                    imageLoadingManagerProvider = { activity.imageLoadingManager },
                    slideshowController = activity.slideshowController,
                    sleepTimerManagerProvider = { activity.sleepTimerManager },
                    audioEmptyStateControllerProvider = { activity.audioEmptyStateController },
                    mediaCapabilities = activity.mediaCapabilities,
                ),
                panelStereoSingleEyeNotifier = activity.panelStereoSingleEyeNotifier,
                memoryProbe = activity.memoryProbe,
                memoryProfileCoordinator = activity.memoryProfileCoordinator,
                decoderFailureTracker = activity.recentDecoderFailureTracker,
                remoteSourceGate = activity.remoteSourceGate,
                statsSink = activity.statsSink,
                streamProtocolSupport = activity.streamProtocolSupport,
            ),
            networkDependencies = VideoPlayerNetworkDependencies(
                credentialsRepository = activity.playerHostFactory.credentialsRepository,
                smbClient = activity.smbClientLazy,
                sftpClient = activity.sftpClientLazy,
                endpointResolver = activity.endpointResolver,
                ftpClient = activity.ftpClientLazy,
                prepareCloudPlaybackStream = dagger.Lazy {
                    EntryPointAccessors.fromApplication(
                        activity.applicationContext,
                        PlayerCloudPlaybackEntryPoint::class.java
                    ).prepareCloudPlaybackStreamUseCase()
                },
            ),
            storeDependencies = VideoPlayerStoreDependencies(
                playbackPositionRepository = activity.playerHostFactory.playbackPositionRepository,
                settingsRepository = activity.playerHostFactory.settingsRepository,
                streamTrackPreferenceUseCase = activity.playerHostFactory.streamTrackPreference,
            ),
        ).also {
            it.setPlayerView(activity.activityBinding.playerView)
            it.onFirstFrameReady = { bitmap, isPlaceholder ->
                activity.imageLoadingManager.triggerVideoBackground(bitmap, isPlaceholder)
            }
            it.onPositionSaved = { activity.viewModel.saveResumeState() }
            it.streamFrameIngestor = activity.streamFrameIngestor
            it.onStreamFrameIngested = activity::onStreamFrameIngested
        }
    }

    fun createPdfViewerManager(): PdfViewerManager {
        return PdfViewerManager(
            root = activity.activityBinding.root,
            networkFileManager = activity.networkFileManager,
            settingsRepository = activity.playerHostFactory.settingsRepository,
            coroutineScope = activity.lifecycleScope,
            callback = object : PdfViewerManager.PdfViewerCallback {
                override fun showError(message: String) { activity.showError(message) }

                override fun displayOcrText(text: String) {
                    activity.textViewerManager.displayOcrText(text)
                }

                override fun shareFileToGoogleLens(file: java.io.File) {
                    activity.shareManager.shareFileToGoogleLens(file)
                }

                override fun isLandscapeMode(): Boolean =
                    activity.resources.configuration.orientation ==
                        android.content.res.Configuration.ORIENTATION_LANDSCAPE

                override fun onEnterFullscreenMode() {
                    if (activity.currentSettings?.hideSystemUiInFullscreen != false) {
                        activity.systemBarsManager.enterFullscreenMode()
                    }
                    activity.activityBinding.toolbar.isVisible = false
                    activity.safeViews.copyToPanel.isVisible = false
                    activity.safeViews.moveToPanel.isVisible = false
                    activity.safeViews.pdfControlsLayout.isVisible = false
                    activity.safeViews.translationOverlay.isVisible = false
                    activity.activityBinding.translationLensOverlay.isVisible = false
                }

                override fun onExitFullscreenMode() {
                    activity.systemBarsManager.exitFullscreenMode()
                    activity.activityBinding.toolbar.isVisible = true
                    activity.safeViews.pdfControlsLayout.isVisible = true
                }
            },
            translationManager = activity.translationManager,
            playbackPositionRepository = activity.playerHostFactory.playbackPositionRepository,
            statsSink = activity.statsSink
        )
    }

    fun createEpubViewerManager(): EpubViewerManager {
        return EpubViewerManager(
            root = activity.activityBinding.root,
            networkFileManager = activity.networkFileManager,
            settingsRepository = activity.playerHostFactory.settingsRepository,
            coroutineScope = activity.lifecycleScope,
            callback = object : EpubViewerManager.EpubViewerCallback {
                override fun showError(message: String) { activity.showError(message) }

                override fun displayTranslatedText(text: String) {
                    activity.textViewerManager.displayTranslatedText(text)
                }
            },
            playbackPositionRepository = activity.playerHostFactory.playbackPositionRepository,
            translationManager = activity.translationManager,
            loadingIndicatorCoordinator = activity.loadingIndicatorCoordinator,
        )
    }

    fun createTextViewerManager(): TextViewerManager {
        val saveFlow = com.sza.fastmediasorter.ui.player.helpers.TextEditorSaveFlow(
            context = activity,
            saveTextNote = activity.viewModel::saveTextNote,
            scope = activity.lifecycleScope
        )
        return TextViewerManager(
            context = activity,
            root = activity.activityBinding.root,
            networkFileManager = activity.networkFileManager,
            settingsRepository = activity.playerHostFactory.settingsRepository,
            coroutineScope = activity.lifecycleScope,
            callback = object : TextViewerManager.TextViewerCallback {
                override fun showError(message: String) { activity.showError(message) }

                override fun showTranslationSettingsDialog() {
                    if (activity.isTranslationButtonManagerInitialized) {
                        activity.translationButtonManager.showTranslationSettingsDialog()
                    }
                }

                override fun exitFullscreenMode() {
                    activity.systemBarsManager.exitFullscreenMode()
                    activity.viewModel.toggleCommandPanel()
                }

                override fun setTouchZonesEnabled(enabled: Boolean) {
                    activity.safeViews.touchZonesOverlay.isVisible = enabled && activity.useTouchZones
                }

                override fun showEncodingDialog() {
                    activity.dialogHelper.showEncodingDialog()
                }

                override fun launchEditorCalculator(initialInput: String) {
                    activity.textEditorCalculatorBridge.launch(initialInput)
                }

                override fun launchSelectionCalculator(initialInput: String) {
                    openCalculatorForSelection(activity, initialInput)
                }

                override fun finishActivity() {
                    activity.setResult(android.app.Activity.RESULT_OK)
                    activity.finish()
                }

                override fun onTextFileSaved(path: String, sizeBytes: Long) =
                    recordTextModify(activity, path, sizeBytes)

                override fun sendToPickResource(): () -> Unit = {
                    activity.dialogAndUiStateManager.showCopyDialog()
                }

                override fun onEditorVisibilityChanged() {
                    if (activity.isDialogAndUiStateManagerInitialized) {
                        activity.dialogAndUiStateManager.filenameOverlayManager
                            ?.setSuppressed(activity._textViewerManager?.isEditorOpen() == true)
                    }
                    if (activity.isCommandPanelControllerReady()) {
                        activity.updateCommandAvailability(activity.viewModel.state.value)
                    }
                }
            },
            translationManager = activity.translationManager,
            saveFlow = saveFlow,
            textNoteStagingRegistry = activity.textNoteStagingRegistry,
            loadingIndicatorCoordinator = activity.loadingIndicatorCoordinator,
            activeNoteDraftStore = activity.activeNoteDraftStore,
        )
    }

    /** Creates the flavor-specific Office document viewer provider (S0301 Phase 02). */
    fun createOfficeDocumentViewerProvider(): com.sza.fastmediasorter.ui.player.helpers.OfficeDocumentViewerProvider =
        com.sza.fastmediasorter.ui.player.helpers.OfficeDocumentViewerProviderFactory().create()

    /** Creates the flavor-specific embedded Office viewer host (S0301 Phase 03). */
    fun createOfficeDocumentViewerHost(): com.sza.fastmediasorter.ui.player.helpers.OfficeDocumentViewerHost =
        com.sza.fastmediasorter.ui.player.helpers.OfficeDocumentViewerProviderFactory().createViewerHost(
            root = activity.activityBinding.root,
            coroutineScope = activity.lifecycleScope,
            callback = object : com.sza.fastmediasorter.ui.player.helpers.OfficeDocumentViewerHost.Callback {
                override fun showError(message: String) { activity.showError(message) }

                override fun onEnterFullscreenMode() {
                    if (activity.currentSettings?.hideSystemUiInFullscreen != false) {
                        activity.systemBarsManager.enterFullscreenMode()
                    }
                }

                override fun onExitFullscreenMode() {
                    activity.systemBarsManager.exitFullscreenMode()
                }

                override fun onTranslateSelection(text: String) {
                    activity.textViewerManager.displayOcrText(text)
                    activity.textViewerManager.forceTranslate()
                }

                override fun onRequireExternalFallback(mediaFile: com.sza.fastmediasorter.domain.model.MediaFile) {
                    // S0301 Phase 05: engine could not render internally - show the explicit
                    // external / share / cancel fallback dialog instead of a silent handoff or a
                    // blank surface. Cancel keeps the player open.
                    activity.shareManager.showOfficeFallbackDialog(mediaFile)
                }
            },
        )
}

/** The file list behind the player learns the new size through the journal it reads on resume. */
private fun recordTextModify(activity: PlayerActivity, path: String, sizeBytes: Long) {
    val manager = activity.lifecycleManager
    val resourceId = manager.currentResourceId() ?: return
    val resourceType = manager.currentResourceType() ?: return
    manager.recordMutation(
        Mutation.Modify(
            resourceId = resourceId,
            canonicalPath = manager.pathNormalizer().canonical(path, resourceType),
            size = sizeBytes,
            width = 0,
            height = 0,
            opId = UUID.randomUUID().toString(),
            timestampMs = System.currentTimeMillis(),
        ),
    )
}
