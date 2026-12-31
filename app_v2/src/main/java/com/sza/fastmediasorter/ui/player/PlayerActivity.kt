package com.sza.fastmediasorter.ui.player

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.RectF
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Trace
import android.view.ActionMode
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleCoroutineScope
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.lifecycleScope
import com.google.android.material.snackbar.Snackbar
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.cache.MediaFilesCacheManager
import com.sza.fastmediasorter.core.input.GamepadInputManager
import com.sza.fastmediasorter.core.network.NetworkStateMonitor
import com.sza.fastmediasorter.core.security.SourcePinProofHost
import com.sza.fastmediasorter.core.security.SourcePinProofs
import com.sza.fastmediasorter.core.storage.RestrictedTreeTargetPolicy
import com.sza.fastmediasorter.core.ui.BaseActivity
import com.sza.fastmediasorter.core.ui.SelfManagedScreenOrientation
import com.sza.fastmediasorter.core.xr.XrDetectionFacade
import com.sza.fastmediasorter.data.network.SmbClient
import com.sza.fastmediasorter.data.remote.ftp.FtpClient
import com.sza.fastmediasorter.data.remote.sftp.SftpClient
import com.sza.fastmediasorter.data.remote.sftp.SftpEndpointResolver
import com.sza.fastmediasorter.data.repository.streams.FaviconAtlasStore
import com.sza.fastmediasorter.data.transfer.local.LocalDestinationClassifier
import com.sza.fastmediasorter.data.transfer.local.LocalDestinationWriter
import com.sza.fastmediasorter.databinding.ActivityPlayerUnifiedBinding
import com.sza.fastmediasorter.domain.compare.ComparePhotoPolicy
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.FileFilter
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.StereoMode
import com.sza.fastmediasorter.domain.repository.ResumeStateRepository
import com.sza.fastmediasorter.ui.common.input.PhysicalKeyboardDetector
import com.sza.fastmediasorter.ui.common.registerConsentGate
import com.sza.fastmediasorter.ui.compare.PhotoCompareActivity
import com.sza.fastmediasorter.ui.main.helpers.SourcePinPromptManager
import com.sza.fastmediasorter.ui.player.contracts.PlayerActionHost
import com.sza.fastmediasorter.ui.player.contracts.PlayerHostCapabilities
import com.sza.fastmediasorter.ui.player.contracts.VideoPlayerHandle
import com.sza.fastmediasorter.ui.player.helpers.DocumentSelectionActionModeAugmentingCallback
import com.sza.fastmediasorter.ui.player.helpers.DocumentSelectionActionModeCallback
import com.sza.fastmediasorter.ui.player.helpers.DrawSaveMode
import com.sza.fastmediasorter.ui.player.helpers.ImageWriteConsentManager
import com.sza.fastmediasorter.ui.player.helpers.PendingWriteConsent
import com.sza.fastmediasorter.ui.player.helpers.PlayerBindingSafeViews
import com.sza.fastmediasorter.ui.player.helpers.PlayerBroadcastEndManager
import com.sza.fastmediasorter.ui.player.helpers.PlayerDialogAndUiStateManager
import com.sza.fastmediasorter.ui.player.helpers.PlayerDisplayMode
import com.sza.fastmediasorter.ui.player.helpers.PlayerFpsMeter
import com.sza.fastmediasorter.ui.player.helpers.PlayerNavigationManager
import com.sza.fastmediasorter.ui.player.helpers.ReaderViewStateCarrier
import com.sza.fastmediasorter.ui.player.helpers.WriteConsentKind
import com.sza.fastmediasorter.ui.player.helpers.applyCompareResult
import com.sza.fastmediasorter.ui.player.helpers.showTrimmedClip
import com.sza.fastmediasorter.ui.player.model.TouchZoneHintType
import com.sza.fastmediasorter.util.image.savedCopyText
import dagger.Lazy
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import javax.inject.Inject

@AndroidEntryPoint
class PlayerActivity :
    BaseActivity<ActivityPlayerUnifiedBinding>(),
    PlayerHostCapabilities,
    PlayerActionHost,
    SelfManagedScreenOrientation,
    com.sza.fastmediasorter.core.share.SharePrintHost,
    com.sza.fastmediasorter.ui.player.helpers.DocumentPrintHost {
    // S0438: a player host keeps the screen on when either the global or the dependent player setting is on.
    override fun keepScreenAwakeFor(settings: AppSettings): Boolean =
        settings.preventSleep || settings.keepScreenOnPlayer

    // S0459 ADR-10: the player is the Print host for the unified «Send to..» menu. DocumentPrintManager
    // owns the async print pipeline and its own capability/error messaging, so this just dispatches.
    override fun printMediaFile(mediaFile: com.sza.fastmediasorter.domain.model.MediaFile): Boolean {
        printManager.printCurrentFile(mediaFile)
        return true
    }

    // S0613: DocumentPrintHost seam - lets DocumentPrintManager run host-agnostically across the
    // in-app player and the standalone document/text players, sharing one print pipeline.
    override val printHostActivity: AppCompatActivity get() = this
    override val printNetworkFileManager get() = networkFileManager
    override fun printOfficeDocument(): Boolean = officeDocumentViewerManager.print()
    override fun showPrintMessage(message: String) {
        Snackbar.make(activityBinding.root, message, Snackbar.LENGTH_LONG).show()
    }

    override fun getViewBinding(): ActivityPlayerUnifiedBinding {
        val binding = ActivityPlayerUnifiedBinding.inflate(layoutInflater)
        return binding
    }

    internal val viewModel: PlayerViewModel by viewModels()

    /** Exposes the protected ViewBinding to internal callback classes in this module. */
    internal val activityBinding: ActivityPlayerUnifiedBinding get() = binding

    // Helper controllers
    internal lateinit var slideshowController: SlideshowController
    internal lateinit var dialogHelper: PlayerDialogHelper
    internal val isDialogHelperInitialized: Boolean
        get() = ::dialogHelper.isInitialized

    // LAZY INITIALIZATION: Video player only created when VIDEO file opened.
    internal var _videoPlayerManager: VideoPlayerManager? = null
    internal val videoPlayerManager: VideoPlayerManager
        get() = _videoPlayerManager ?: PlayerViewerFactory(this).createVideoPlayerManager().also { _videoPlayerManager = it }

    // S0021: lazy-initialised FPS meter for the flat 2D player overlay.
    internal val playerFpsMeter: PlayerFpsMeter = PlayerFpsMeter()
    private var playerFpsCollectorStarted: Boolean = false
    private var playerReadyTraceEmitted: Boolean = false
    internal var playerFpsCollectorStartedAccess: Boolean
        get() = playerFpsCollectorStarted
        set(value) { playerFpsCollectorStarted = value }

    // Tracks lifecycle-induced togglePause() from onPause() so onResumeWithViews() can reverse it. Prevents isPaused from leaking across background/resume cycles and breaking playWhenReady on next load.
    internal var wasToggledPausedByLifecycle = false

    @Inject
    lateinit var browseTransferCoordinator: com.sza.fastmediasorter.ui.browse.transfer.BrowseFileTransferCoordinator

    internal lateinit var fileOperationsHandler: FileOperationsHandler
    internal lateinit var playerFileOperationQueue: com.sza.fastmediasorter.ui.player.fileops.PlayerFileOperationQueue
    internal val isPlayerFileOperationQueueInitialized: Boolean
        get() = ::playerFileOperationQueue.isInitialized
    internal lateinit var playerFolderPickerHandler: com.sza.fastmediasorter.ui.player.helpers.PlayerFolderPickerHandler
    internal lateinit var destinationButtonsManager: DestinationButtonsManager
    internal lateinit var navigationManager: PlayerNavigationManager
    internal lateinit var commandPanelController: CommandPanelController
    internal lateinit var imageLoadingManager: ImageLoadingManager
    internal val isImageLoadingManagerInitialized: Boolean
        get() = ::imageLoadingManager.isInitialized

    // Session-scoped notifier for the panel single-eye toast (spec_panel-stereo-single-eye Phase 05).
    internal val panelStereoSingleEyeNotifier =
        com.sza.fastmediasorter.ui.player.helpers.PanelStereoSingleEyeNotifier()
    internal var audioEmptyStateController: com.sza.fastmediasorter.ui.player.helpers.AudioEmptyStateController? = null
    internal lateinit var mediaLoaderManager: com.sza.fastmediasorter.ui.player.helpers.PlayerMediaLoaderManager
    internal val isMediaLoaderManagerInitialized: Boolean
        get() = ::mediaLoaderManager.isInitialized
    internal var audioServiceController: com.sza.fastmediasorter.ui.player.helpers.AudioServiceController? = null
    internal var nowPlayingManager: com.sza.fastmediasorter.ui.player.helpers.NowPlayingManager? = null
    internal var sleepTimerManager: com.sza.fastmediasorter.ui.player.helpers.SleepTimerManager? = null
    internal var pipManager: com.sza.fastmediasorter.ui.player.helpers.PictureInPictureManager? = null

    // S1549: NOT a `by lazy`. A lazy never recomputes, so after a re-inflate it would keep handing
    // out accessors resolved against the discarded hierarchy no matter how the binding is reassigned.
    // Every consumer (PlayerViewerFactory included) reads through this property, so dropping the
    // cached instance is enough to re-point all of them.
    private var _safeViews: PlayerBindingSafeViews? = null
    internal val safeViews: PlayerBindingSafeViews
        get() = _safeViews ?: PlayerBindingSafeViews(binding).also { _safeViews = it }

    /** S1549: drop the cached [safeViews] so the next read resolves against the current binding. */
    internal fun invalidateSafeViews() {
        _safeViews = null
    }

    /** S1549: orientation the current content view was inflated for; a flip drives the re-inflate. */
    private var lastAppliedOrientation = Configuration.ORIENTATION_UNDEFINED

    /** S1549: owns the per-holder re-bind operations after a re-inflate (see its KDoc inventory). */
    private val playerLayoutRebindManager =
        com.sza.fastmediasorter.ui.player.helpers.PlayerLayoutRebindManager()

    internal lateinit var dialogAndUiStateManager: PlayerDialogAndUiStateManager

    internal val photoSlideshowControlManager by lazy {
        com.sza.fastmediasorter.ui.player.helpers.PhotoSlideshowControlManager(this, viewModel)
    }

    internal val slideshowControlsOverlayManager by lazy {
        com.sza.fastmediasorter.ui.player.helpers.SlideshowControlsOverlayManager(this, viewModel)
    }

    // S0550: assigned late in PlayerManagerInitializer.initUiCoordinators(); the slideshow callback
    // can fire during init (initial displayImage -> updateSlideshowState -> stopSlideshow) before
    // this manager exists. Callers must gate UI sync on this readiness flag.
    internal val isDialogAndUiStateManagerInitialized: Boolean
        get() = ::dialogAndUiStateManager.isInitialized

    internal lateinit var audioSlideshowPhotoModeManager:
        com.sza.fastmediasorter.ui.player.helpers.AudioSlideshowPhotoModeManager
    internal lateinit var keyboardHandler: com.sza.fastmediasorter.ui.player.helpers.PlayerKeyboardHandler
    internal lateinit var networkFileManager: com.sza.fastmediasorter.ui.player.helpers.NetworkFileManager
    internal lateinit var observerManager: PlayerObserverManager
    internal lateinit var slideshowResourceAvailabilityManager:
        com.sza.fastmediasorter.ui.player.helpers.SlideshowResourceAvailabilityManager
    internal lateinit var playerManagerInitializer: PlayerManagerInitializer
    internal var areAudioBackgroundManagersConfigured: Boolean = false

    // LAZY INITIALIZATION: Document viewers only created when needed.
    internal var _pdfViewerManager: com.sza.fastmediasorter.ui.player.helpers.PdfViewerManager? = null
    internal val pdfViewerManager: com.sza.fastmediasorter.ui.player.helpers.PdfViewerManager
        get() = _pdfViewerManager ?: PlayerViewerFactory(this).createPdfViewerManager().also { _pdfViewerManager = it }

    /** True when PdfViewerManager is initialized AND PDF is active; lets gesture handlers route without triggering lazy init. */
    internal fun isPdfActive(): Boolean = _pdfViewerManager?.isPdfActive() == true

    internal var _epubViewerManager: com.sza.fastmediasorter.ui.player.helpers.EpubViewerManager? = null
    internal val epubViewerManager: com.sza.fastmediasorter.ui.player.helpers.EpubViewerManager
        get() = _epubViewerManager ?: PlayerViewerFactory(this).createEpubViewerManager().also { _epubViewerManager = it }

    internal var _textViewerManager: com.sza.fastmediasorter.ui.player.helpers.TextViewerManager? = null
    internal val textViewerManager: com.sza.fastmediasorter.ui.player.helpers.TextViewerManager
        get() = _textViewerManager ?: PlayerViewerFactory(this).createTextViewerManager().also { _textViewerManager = it }

    // S0301 Phase 02: flavor-safe Office viewer decision provider (market = external,
    // noLegal = embedded viewer wired in Phase 03). Created once, no Activity side effects.
    internal val officeDocumentViewerProvider: com.sza.fastmediasorter.ui.player.helpers.OfficeDocumentViewerProvider by lazy {
        PlayerViewerFactory(this).createOfficeDocumentViewerProvider()
    }

    // S0301 Phase 03: embedded Office viewer host. Market = no-op (external handoff stays),
    // noLegal = engine-backed read-only in-app viewer. Lazily created on first internal open.
    internal var _officeDocumentViewerManager: com.sza.fastmediasorter.ui.player.helpers.OfficeDocumentViewerHost? = null
    internal val officeDocumentViewerManager: com.sza.fastmediasorter.ui.player.helpers.OfficeDocumentViewerHost
        get() = _officeDocumentViewerManager
            ?: PlayerViewerFactory(this).createOfficeDocumentViewerHost().also { _officeDocumentViewerManager = it }
    internal lateinit var uiStateCoordinator: com.sza.fastmediasorter.ui.player.helpers.PlayerUiStateCoordinator
    internal lateinit var undoOperationManager: com.sza.fastmediasorter.ui.player.helpers.UndoOperationManager
    internal lateinit var playerSettingsManager: com.sza.fastmediasorter.ui.player.helpers.PlayerSettingsManager
    internal val isPlayerSettingsManagerInitialized: Boolean
        get() = ::playerSettingsManager.isInitialized
    internal lateinit var cloudAuthManager: com.sza.fastmediasorter.ui.browse.managers.BrowseCloudAuthManager
    internal val isCloudAuthManagerInitialized: Boolean
        get() = ::cloudAuthManager.isInitialized
    internal lateinit var translationManager: com.sza.fastmediasorter.ui.player.helpers.TranslationManager
    internal val isTranslationManagerInitialized: Boolean
        get() = ::translationManager.isInitialized
    internal lateinit var touchZoneGestureManager: com.sza.fastmediasorter.ui.player.helpers.TouchZoneGestureManager
    internal lateinit var translationButtonManager: com.sza.fastmediasorter.ui.player.helpers.TranslationButtonManager
    internal val isTranslationButtonManagerInitialized: Boolean
        get() = ::translationButtonManager.isInitialized
    internal lateinit var exoPlayerControlsManager: com.sza.fastmediasorter.ui.player.helpers.ExoPlayerControlsManager
    internal lateinit var searchControlsManager: com.sza.fastmediasorter.ui.player.helpers.SearchControlsManager
    internal lateinit var lifecycleManager: com.sza.fastmediasorter.ui.player.helpers.PlayerLifecycleManager
    internal lateinit var controlsSetupManager: com.sza.fastmediasorter.ui.player.helpers.PlayerControlsSetupManager
    internal lateinit var gestureSetupManager: com.sza.fastmediasorter.ui.player.helpers.PlayerGestureSetupManager
    internal lateinit var imageOcrManager: com.sza.fastmediasorter.ui.player.helpers.ImageOcrManager
    internal lateinit var lyricsManager: com.sza.fastmediasorter.ui.player.helpers.LyricsManager
    internal val isLyricsManagerInitialized: Boolean
        get() = ::lyricsManager.isInitialized
    internal lateinit var googleLensButtonsManager: com.sza.fastmediasorter.ui.player.helpers.GoogleLensButtonsManager
    internal lateinit var systemBarsManager: com.sza.fastmediasorter.ui.player.helpers.SystemBarsManager
    internal lateinit var imageTranslationManager:
        com.sza.fastmediasorter.ui.player.helpers.PlayerImageTranslationManager
    internal lateinit var shareManager: com.sza.fastmediasorter.ui.player.helpers.PlayerShareManager
    internal lateinit var printManager: com.sza.fastmediasorter.ui.player.helpers.DocumentPrintManager
    internal lateinit var eventHandler: com.sza.fastmediasorter.ui.player.helpers.PlayerEventHandler
    internal lateinit var castMediaManager: com.sza.fastmediasorter.core.cast.CastController
    internal val isCastMediaManagerInitialized: Boolean
        get() = ::castMediaManager.isInitialized
    internal lateinit var saveVideoFrameManager: com.sza.fastmediasorter.ui.player.helpers.SaveVideoFrameManager
    internal lateinit var imageCropManager: com.sza.fastmediasorter.ui.player.helpers.ImageCropManager
    internal lateinit var touchZoneSetupManager: com.sza.fastmediasorter.ui.player.helpers.PlayerTouchZoneSetupManager
    internal lateinit var audioMetadataManager: com.sza.fastmediasorter.ui.player.helpers.PlayerAudioMetadataManager
    internal lateinit var playerPrefetchManager: com.sza.fastmediasorter.ui.player.helpers.PlayerPrefetchManager
    internal lateinit var blackScreenOverlayManager: com.sza.fastmediasorter.ui.player.helpers.BlackScreenOverlayManager
    internal lateinit var textEditorCalculatorBridge:
        com.sza.fastmediasorter.ui.player.helpers.TextEditorCalculatorBridge
    internal var playerVrLaunchManager: com.sza.fastmediasorter.ui.player.helpers.PlayerVrLaunchManager? = null
    private val videoErrorOverlayController by lazy {
        com.sza.fastmediasorter.ui.player.helpers.VideoPlaybackErrorOverlayController(
            overlayBinding = { binding.videoErrorOverlayContainer },
            onOpenExternal = { filePath -> shareManager.openInExternalPlayer(filePath) },
            onNextFile = { navigationManager.navigateNextFromControl(manual = true) },
            onShowDetails = { title, message, details ->
                com.sza.fastmediasorter.ui.dialog.ScrollableTextDialog.show(
                    context = this,
                    title = title,
                    message = message,
                    details = details,
                )
            },
            isInPictureInPicture = { isInPipModeNow() },
        )
    }
    private var isVideoErrorOverlayInitialized = false

    override fun startActionMode(callback: ActionMode.Callback?, type: Int): ActionMode? {
        val documentCallback = if (type == ActionMode.TYPE_FLOATING) {
            getDocumentSelectionActionModeCallback()
        } else {
            null
        }
        return if (documentCallback != null && callback != null) {
            super.startActionMode(DocumentSelectionActionModeAugmentingCallback(callback, documentCallback), type)
        } else {
            super.startActionMode(callback, type)
        }
    }

    private fun getDocumentSelectionActionModeCallback(): DocumentSelectionActionModeCallback? {
        val officeCallback = _officeDocumentViewerManager
            ?.takeIf { it.isActive }
            ?.getSelectionActionModeCallback()
        if (officeCallback != null) return officeCallback

        return _epubViewerManager
            ?.takeIf { activityBinding.epubWebView.isVisible }
            ?.getSelectionActionModeCallback()
    }

    // S0200 Phase 04c: googleSignInLauncher removed - Credential Manager replaces the
    // activity-result handshake. Drive sign-in goes through GoogleIdentityRepository.signInPrimary.

    internal val openViewModelConsent = registerConsentGate { viewModel.consentGate }

    // Android 11+ batch delete permission (createDeleteRequest)
    internal val batchDeletePermissionLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        val queuedOperation = lifecycleManager.consumePendingBatchDeleteOperation()
        if (queuedOperation != null && isPlayerFileOperationQueueInitialized) {
            playerFileOperationQueue.resumeAfterPermission(
                granted = result.resultCode == Activity.RESULT_OK,
                op = queuedOperation,
            )
        } else {
            // Do NOT pass currentFile here - the player may have already advanced to the next file via
            // optimistic navigation before the dialog was shown. The correct source path was stored by
            // lifecycleManager.storePendingBatchDelete() at the moment the dialog was launched.
            lifecycleManager.handleBatchDeleteResult(result.resultCode)
        }
    }

    override val imageWriteConsentManager = ImageWriteConsentManager(
        activity = this,
        ioDispatcherProvider = { ioDispatcher },
        callback = createImageWriteConsentCallback(),
    )

    private fun createImageWriteConsentCallback() = object : ImageWriteConsentManager.Callback {
        override fun onOverwriteSucceeded(request: PendingWriteConsent, bytes: ByteArray) {
            when (request.kind) {
                WriteConsentKind.PLAYER_DRAW -> {
                    if (::playerDrawingSaveHelper.isInitialized) {
                        playerDrawingSaveHelper.onWriteConsentOverwriteSucceeded(request, bytes)
                    } else {
                        setResult(Activity.RESULT_OK)
                        viewModel.refreshCurrentFileInfo()
                        reloadCurrentImageInPlace()
                        Toast.makeText(this@PlayerActivity, R.string.draw_save_ok_toast, Toast.LENGTH_SHORT).show()
                        if (request.drawMode == DrawSaveMode.SAVE_AND_CLOSE) finish()
                    }
                }
                WriteConsentKind.IMAGE_EDIT -> {
                    if (isDialogHelperInitialized) dialogHelper.dismissImageEditDialog()
                    imageEditFactory.applyImageEditPlan.recordEditStat()
                    viewModel.refreshCurrentFileInfo()
                    reloadCurrentImageInPlace()
                    Toast.makeText(this@PlayerActivity, R.string.toast_image_edits_applied, Toast.LENGTH_SHORT).show()
                }
                WriteConsentKind.CROP -> {
                    if (::cropDelegate.isInitialized) {
                        cropDelegate.onWriteConsentOverwriteSucceeded()
                    } else {
                        viewModel.refreshCurrentFileInfo()
                        reloadCurrentImageInPlace()
                    }
                }
                WriteConsentKind.STANDALONE_DRAW -> Unit
            }
        }

        override fun onCopySaved(request: PendingWriteConsent, savedPath: String, bytes: ByteArray) {
            when (request.kind) {
                WriteConsentKind.PLAYER_DRAW -> {
                    if (::playerDrawingSaveHelper.isInitialized) {
                        playerDrawingSaveHelper.onWriteConsentCopySaved(request, savedPath, bytes)
                    } else {
                        onFileSavedInFolder(savedPath)
                        if (request.drawMode == DrawSaveMode.SAVE_AND_CLOSE) finish()
                    }
                }
                WriteConsentKind.IMAGE_EDIT -> {
                    if (isDialogHelperInitialized) dialogHelper.dismissImageEditDialog()
                    imageEditFactory.applyImageEditPlan.recordEditStat()
                    onFileSavedInFolder(savedPath)
                }
                WriteConsentKind.CROP -> {
                    if (::cropDelegate.isInitialized) {
                        cropDelegate.onWriteConsentCopySaved(savedPath)
                    } else {
                        onFileSavedInFolder(savedPath)
                    }
                }
                WriteConsentKind.STANDALONE_DRAW -> Unit
            }
        }

        override fun onCancelled(request: PendingWriteConsent) {
            if (request.kind == WriteConsentKind.CROP && ::cropDelegate.isInitialized) {
                cropDelegate.onWriteConsentCancelled()
            }
        }
    }

    internal val folderPickerLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (::playerFolderPickerHandler.isInitialized) playerFolderPickerHandler.onFolderPicked(uri)
    }

    internal val textEditorCalculatorLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (::textEditorCalculatorBridge.isInitialized) {
            textEditorCalculatorBridge.handleResult(result)
        }
    }

    internal val clipTrimLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) { result -> showTrimmedClip(result.data) }

    internal val comparePhotoLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) applyCompareResult(result.data)
    }

    internal fun launchCompareWithNext() {
        val state = viewModel.state.value
        val currentFile = state.currentFile ?: return
        val nextImage = ComparePhotoPolicy.findNextComparableImage(state.files, state.currentIndex)
        if (nextImage == null) {
            Toast.makeText(this, R.string.compare_no_next_image, Toast.LENGTH_SHORT).show()
            return
        }
        val intent = PhotoCompareActivity.createIntent(
            context = this,
            first = currentFile,
            second = nextImage,
            fallbackResourceId = state.resource?.id,
        )
        comparePhotoLauncher.launch(intent)
    }

    internal val hideControlsHandler = Handler(Looper.getMainLooper())
    internal val loadingIndicatorHandler = Handler(Looper.getMainLooper())

    /**
     * S0704: single visibility owner of the shared `R.id.progressBar`. Every former direct writer
     * (reactive driver, image cycle, ExoPlayer/OCR/translation/PDF/text/EPUB) now requests show/hide
     * by source through this coordinator instead of racing on `progressBar.isVisible`. Created lazily
     * on first manager wiring, before any media manager needs it.
     */
    internal val loadingIndicatorCoordinator by lazy {
        com.sza.fastmediasorter.ui.player.helpers.PlayerLoadingIndicatorCoordinator(
            progressBar = binding.progressBar,
            handler = loadingIndicatorHandler,
            isDestroyed = { isDestroyed || isFinishing },
        )
    }

    internal val touchZoneDetector = TouchZoneDetector()
    internal var useTouchZones = true // Use touch zones for images, gestures for video
    internal var loadFullSizeImages = false // Load full-size images with PhotoView (3-zone mode)
    internal var nineZoneGridEnabled = false // S0620: false (default) -> fullscreen uses the safe 3-zone layout
    internal val shownHintTypes = mutableSetOf<TouchZoneHintType>() // Track per-type hints shown in this session
    internal var slideshowModeRequested = false // Auto-start slideshow when files are loaded
    internal var isExplicitFullscreenMode = false // User requested fullscreen via button

    // Track current file path to avoid reloading when only metadata changes (e.g., isFavorite)
    internal var currentFilePath: String? = null

    // S1963: owns the playback-order mode - where it is persisted and how it reaches the live engine.
    private val playbackOrderManager =
        com.sza.fastmediasorter.ui.player.helpers.PlaybackOrderManager(this)

    // Current settings cached for overlay visibility
    internal var currentSettings: AppSettings? = null

    // S0162: screen rotation manager + accelerometer availability (lazy: deferred until first use)
    internal val screenRotationManager = com.sza.fastmediasorter.ui.player.helpers.ScreenRotationManager()
    internal val hasAccelerometer: Boolean by lazy { screenRotationManager.isAccelerometerPresent(this) }

    // S0667: single decision point mapping device orientation to fullscreen/command-panel mode.
    private val orientationModeManager = com.sza.fastmediasorter.ui.player.helpers.PlayerOrientationModeManager()

    // Session-scoped translation settings (reset when exiting Browse/Resource)
    internal var translationSessionSettings = com.sza.fastmediasorter.domain.models.TranslationSessionSettings()

    // Gesture callback for custom PhotoView zoom handling
    internal lateinit var playerGestureCallback: com.sza.fastmediasorter.ui.player.callbacks.PlayerGestureCallbackImpl

    // Injected dependencies for network playback
    @Inject internal lateinit var smbClientLazy: Lazy<SmbClient>

    @Inject @field:com.sza.fastmediasorter.core.di.IoDispatcher
    internal lateinit var ioDispatcher: kotlinx.coroutines.CoroutineDispatcher

    @Inject internal lateinit var sftpClientLazy: Lazy<SftpClient>

    @Inject internal lateinit var ftpClientLazy: Lazy<FtpClient>

    // S1379: the sanctioned reader of the compile-time background-audio axis; the player helpers get
    // the resolved value from here instead of reading the build flag themselves (CLAUDE.md Rule 14).
    @Inject lateinit var capabilityAvailability: com.sza.fastmediasorter.core.capability.CapabilityAvailability

    @Inject lateinit var networkStateMonitor: NetworkStateMonitor

    // S1006: reachable-endpoint resolver forwarded to VideoPlayerManager for multi-path SFTP playback.
    @Inject lateinit var endpointResolver: SftpEndpointResolver

    @Inject lateinit var xrDetectionFacade: XrDetectionFacade

    // S4444: a broadcast row's stop - ended, reconnect or lost connection (LIVE-BROADCAST item T).
    @Inject internal lateinit var broadcastEnd: PlayerBroadcastEndManager

    @Inject internal lateinit var broadcastCastManager:
        com.sza.fastmediasorter.ui.broadcast.helpers.BroadcastCastManager

    @Inject lateinit var castControllerFactory: com.sza.fastmediasorter.core.cast.CastControllerFactory

    @Inject lateinit var activeCastControllerHolder: com.sza.fastmediasorter.core.cast.ActiveCastControllerHolder

    @Inject lateinit var vrLaunchPayloadHolder: com.sza.fastmediasorter.core.xr.VrLaunchPayloadHolder

    @Inject internal lateinit var dropboxClientLazy: Lazy<com.sza.fastmediasorter.data.cloud.DropboxClient>

    @Inject internal lateinit var oneDriveClientLazy: Lazy<com.sza.fastmediasorter.data.cloud.OneDriveRestClient>

    @Inject internal lateinit var restrictedTreeTargetPolicy: RestrictedTreeTargetPolicy

    // S0459: unified «Send to..» menu manager; accessed by PlayerCommandPanelCallbackImpl.
    @Inject internal lateinit var sendToMenuManager: com.sza.fastmediasorter.ui.share.SendToMenuManager

    @Inject lateinit var playerHostFactory: PlayerHostFactory

    // S1382: forwarded into NowPlayingManager so the background-playback bar can resolve a stream's
    // own favicon from the atlas sidecar.
    @Inject lateinit var faviconAtlasStore: FaviconAtlasStore

    // S0473: usage-statistics sink, forwarded into the manually-constructed player managers
    // (video/image/pdf) via PlayerViewerFactory and PlayerManagerInitializer.
    @Inject lateinit var statsSink: com.sza.fastmediasorter.domain.stats.StatsSink

    // S0207 Phase 01: passed to VideoPlayerManager via PlayerViewerFactory for PRE_PLAY / AFTER_STATE_READY probes.
    @Inject lateinit var memoryProbe: com.sza.fastmediasorter.core.memory.MemoryProbe

    @Inject lateinit var memoryProfileCoordinator: com.sza.fastmediasorter.core.memory.MemoryProfileCoordinator

    // S0213 Pillar A: passed to VideoPlayerManager and PlayerMediaLoaderManager for decoder-error cooldown.
    @Inject lateinit var recentDecoderFailureTracker: com.sza.fastmediasorter.core.playback.RecentDecoderFailureTracker

    // S0391: source-availability gate; threaded into VideoPlayerManager and PlayerMediaLoaderManager.
    @Inject lateinit var remoteSourceGate: com.sza.fastmediasorter.core.capability.RemoteSourceAvailabilityGate

    // S0565: flavor-gated stream-protocol support; threaded into VideoPlayerManager for RTSP isolation.
    @Inject lateinit var streamProtocolSupport: com.sza.fastmediasorter.domain.player.StreamProtocolSupport

    @Inject lateinit var streamFrameIngestor: com.sza.fastmediasorter.domain.streams.StreamFrameIngestor

    // S0436: flavor-resolved capability layer; passed down to the player-manager cascade in place of BuildConfig.SUPPORT_* reads.
    @Inject lateinit var mediaCapabilities: com.sza.fastmediasorter.core.capability.MediaCapabilities

    // S4037: shared runtime SFTP host-key re-pin confirmation; the playback callback hands mismatches to it.
    @Inject lateinit var hostKeyRepinPrompter: com.sza.fastmediasorter.ui.dialog.HostKeyRepinPrompter

    // S0213 Pillar C: source of FAIL-verdict events; collected by observeData() into a one-shot snackbar.
    @Inject lateinit var memoryDegradationSignal: com.sza.fastmediasorter.core.memory.MemoryDegradationSignal

    /** Per-Activity guard so the degradation snackbar is shown at most once per player session. */
    private var memoryAlertShownInSession: Boolean = false
    internal var memoryAlertShownInSessionAccess: Boolean
        get() = memoryAlertShownInSession
        set(value) { memoryAlertShownInSession = value }

    @Inject lateinit var imageEditFactory: ImageEditFactory

    @Inject lateinit var deliveredAudioVisualizationSource:
        com.sza.fastmediasorter.data.delivery.DeliveredAudioVisualizationSource

    @Inject lateinit var localDestinationClassifier: LocalDestinationClassifier

    @Inject lateinit var localDestinationWriter: LocalDestinationWriter

    @Inject internal lateinit var unifiedCacheLazy: Lazy<com.sza.fastmediasorter.core.cache.UnifiedFileCache>

    // S1060: manages fallback to alternative playback engines (e.g. libVLC)
    @Inject
    internal lateinit var altEngineFallbackManager:
        com.sza.fastmediasorter.ui.player.helpers.AltEngineFallbackManager

    // S1971: offers the download when an alt engine could play the file but its payload is not here yet
    @Inject
    internal lateinit var deliveryEnableInterceptor:
        com.sza.fastmediasorter.ui.delivery.DeliveryEnableInterceptor

    @Inject lateinit var mediaFilesCacheManager: MediaFilesCacheManager

    @Inject lateinit var gamepadInputManager: GamepadInputManager

    @Inject internal lateinit var smbFileOperationHandlerLazy:
        Lazy<com.sza.fastmediasorter.data.network.SmbFileOperationHandler>

    @Inject internal lateinit var sftpFileOperationHandlerLazy:
        Lazy<com.sza.fastmediasorter.data.network.SftpFileOperationHandler>

    @Inject internal lateinit var ftpFileOperationHandlerLazy:
        Lazy<com.sza.fastmediasorter.data.network.FtpFileOperationHandler>

    @Inject internal lateinit var cloudFileOperationHandlerLazy:
        Lazy<com.sza.fastmediasorter.data.cloud.CloudFileOperationHandler>

    // S0242 Phase 02: passed to PlayerLifecycleManager so successful file ops are journaled
    // for the Browse Reconciler instead of returned via an Intent extra.
    @Inject lateinit var mutationJournal: com.sza.fastmediasorter.domain.mutation.MutationJournal

    @Inject lateinit var pathNormalizer: com.sza.fastmediasorter.domain.path.PathNormalizer

    @Inject lateinit var imageClipboardWriter: com.sza.fastmediasorter.core.clipboard.ImageClipboardWriter

    @Inject lateinit var saveFallbackNotifier: com.sza.fastmediasorter.core.save.SaveFallbackNotifier

    @Inject
    @com.sza.fastmediasorter.core.di.ApplicationScope
    lateinit var fileOpsAppScope: kotlinx.coroutines.CoroutineScope

    @Inject internal lateinit var backgroundMusicManagerLazy:
        Lazy<com.sza.fastmediasorter.ui.player.helpers.BackgroundMusicManager>

    @Inject internal lateinit var audioBackgroundPhotosManagerLazy:
        Lazy<com.sza.fastmediasorter.ui.player.helpers.AudioBackgroundPhotosManager>

    @Inject lateinit var okHttpClient: okhttp3.OkHttpClient

    @Inject lateinit var keyBindingManager: com.sza.fastmediasorter.core.input.KeyBindingManager

    internal val smbFileOperationHandler: com.sza.fastmediasorter.data.network.SmbFileOperationHandler get() = smbFileOperationHandlerLazy.get()
    internal val sftpFileOperationHandler: com.sza.fastmediasorter.data.network.SftpFileOperationHandler get() = sftpFileOperationHandlerLazy.get()
    internal val ftpFileOperationHandler: com.sza.fastmediasorter.data.network.FtpFileOperationHandler get() = ftpFileOperationHandlerLazy.get()
    internal val cloudFileOperationHandler: com.sza.fastmediasorter.data.cloud.CloudFileOperationHandler get() = cloudFileOperationHandlerLazy.get()
    internal val backgroundMusicManager: com.sza.fastmediasorter.ui.player.helpers.BackgroundMusicManager get() = backgroundMusicManagerLazy.get()
    internal val audioBackgroundPhotosManager: com.sza.fastmediasorter.ui.player.helpers.AudioBackgroundPhotosManager get() = audioBackgroundPhotosManagerLazy.get()

    internal val hideControlsRunnable = Runnable {
        if (!isDestroyed && !isFinishing && !viewModel.state.value.isPaused) viewModel.toggleControls()
    }

    // S0028: per-window resume state isolation
    internal lateinit var windowId: String

    override fun shouldEnableEdgeToEdge(): Boolean = false

    // Media playback fills the TV frame edge-to-edge; controls handle their own safe margins.
    override val applyTvOverscanSafeArea: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        // Apply the LargePlayerControls theme overlay (when "Compact elements" is OFF) BEFORE super.onCreate → setContentView. DefaultTimeBar reads bar/touch/scrubber sizes from XML once at inflate; switching layouts requires app restart.
        com.sza.fastmediasorter.ui.player.helpers.PlayerLayoutModePrefs.applyControlsThemeOverlay(this)
        // PlayerActivity uses Edge-to-Edge ALWAYS to allow precise manual insets control.
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false)
        // S0028: resolve windowId before any use-case call
        windowId = savedInstanceState?.getString(EXTRA_WINDOW_ID)
            ?: intent.getStringExtra(EXTRA_WINDOW_ID)
            ?: ResumeStateRepository.WINDOW_ID_MAIN
        super.onCreate(savedInstanceState)
        SourcePinPromptManager(this, viewModel.sourcePinSession).attach()
        broadcastEnd.bind(this)
        lifecycleManager = com.sza.fastmediasorter.ui.player.helpers.PlayerLifecycleManager(
            activity = this,
            viewModel = viewModel,
            lifecycle = lifecycle,
            mutationJournal = mutationJournal,
            pathNormalizer = pathNormalizer,
        )
        lifecycleManager.onCreate(savedInstanceState)
        slideshowModeRequested = lifecycleManager.isSlideshowModeRequested()
        if (!slideshowModeRequested && viewModel.resumeSlideshowEnabled) {
            slideshowModeRequested = true
        }
        lastAppliedOrientation = resources.configuration.orientation
        orientationModeManager.consumeQuarterTurn(ContextCompat.getDisplayOrDefault(this).rotation)
        initializeManagers()
        commandPanelController.isExchangeBroadcastCastAvailableProvider = { path ->
            broadcastCastManager.canCastPlaybackUrl(path)
        }
        broadcastCastManager.bindWatchedBroadcasts(this) {
            commandPanelController.refreshCachedAvailability()
        }
        playerFolderPickerHandler.restoreState(savedInstanceState)
        // S0159: pre-activate draw overlay when launched from Browse overflow ⋮ menu
        if (intent.getBooleanExtra(EXTRA_ACTIVATE_DRAW_MODE, false)) {
            window.decorView.post {
                if (isDrawOverlayManagerReady) {
                    syncDrawOverlayCurrentFile()
                    imageDrawOverlayManager.enterDrawMode()
                }
            }
        }
        // S0189: signal textViewerManager to enter edit mode once text content finishes loading
        if (intent.getBooleanExtra(EXTRA_TEXT_EDIT_MODE_ON_OPEN, false)) {
            textViewerManager.setAutoOpenEditMode(true)
        }
        // After the intent flag: an editor saved at process death names its file and must win.
        editorRestoreManager.restoreState(savedInstanceState)
        // S0162: pass accelerometer capability once; ViewModel launches settings collector internally
        viewModel.initRotationCapability(hasAccelerometer)
        setupToolbar()
        setupControls()
        translationButtonManager.setupTranslationDefaults()
        translationButtonManager.setupTranslationButtonIcons()
        setupGoogleLensButtons()
        setupCommandPanelControls()
        setupTouchZones()
        binding.root.post {
            // A quick configuration change can destroy the activity before this deferred post runs;
            // the binding is already released then, so reading it would throw.
            if (isDestroyed) return@post
            updateSystemBarsForPlayer(viewModel.state.value.showCommandPanel)
            initEnterFullscreenOnLaunch(savedInstanceState)
        }
    }

    /**
     * S0694/S0820: certain launches enter fullscreen immediately - a live video stream (S0694) or,
     * when the "open video in fullscreen" setting is on, an ordinary video file opened from Browse
     * with no per-resource command-panel override (S0820). Both producers resolve the decision
     * before building the intent (the media type/stream-ness is not reliably known here at first
     * layout) and pass the final result via [EXTRA_ENTER_FULLSCREEN] - trust it directly. Runs only
     * on a fresh launch - a process-death recreation must not re-force fullscreen after the user has
     * manually exited it. enterFullscreenMode() is idempotent.
     */
    private fun initEnterFullscreenOnLaunch(savedInstanceState: Bundle?) {
        if (savedInstanceState != null) return
        if (!intent.getBooleanExtra(EXTRA_ENTER_FULLSCREEN, false)) return
        viewModel.enterFullscreenMode()
        updateSystemBarsForPlayer(viewModel.state.value.showCommandPanel)
    }

    /**
     * S2230: the PiP-on-ready entry, called from [PlayerPlaybackCallbackImpl.onPlaybackReady].
     * One-shot per activity instance; if the system refuses the entry (or the shell lacks PiP) the
     * player simply stays fullscreen - no error surface (strategic §7 risk row 2 of S2230).
     */
    fun enterPipOnPlaybackReadyIfNeeded() {
        val canEnter = !pipOnReadyFired &&
            intent.getBooleanExtra(EXTRA_ENTER_PIP_ON_READY, false) &&
            viewModel.state.value.currentFile?.type != MediaType.AUDIO
        if (!canEnter) return
        pipOnReadyFired = true
        Timber.i("PlayerActivity: entering picture-in-picture on playback ready")
        pipManager?.enterPictureInPicture()
    }

    internal fun isInPipModeNow(): Boolean =
        pipManager?.isInPipMode == true ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode)

    private var pipOnReadyFired = false

    /** Initialize all helper managers - delegates to PlayerManagerInitializer. */
    private fun initializeManagers() {
        playerManagerInitializer = PlayerManagerInitializer(this)
        playerManagerInitializer.initialize()
        altEngineFallbackManager.bindViewStub(binding.altEngineViewStub)
    }

    internal fun shouldUseAudioBackgroundManagers(state: PlayerViewModel.PlayerState): Boolean {
        return state.currentFile?.type == MediaType.AUDIO ||
            state.isSlideShowActive ||
            state.enableSlideshowBackgroundMusic ||
            state.enablePhotosDuringAudio ||
            state.slideshowMusicResourceId != null ||
            state.audioBackgroundPhotosResourceId != null ||
            (::audioSlideshowPhotoModeManager.isInitialized && audioSlideshowPhotoModeManager.isActive)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::windowId.isInitialized) outState.putString(EXTRA_WINDOW_ID, windowId)
        if (::playerFolderPickerHandler.isInitialized) playerFolderPickerHandler.saveState(outState)
        editorRestoreManager.saveState(outState)
    }

    private val editorRestoreManager by lazy {
        com.sza.fastmediasorter.ui.player.helpers.PlayerEditorRestoreManager(this)
    }

    // S0293: forward multi-window / desktop-mode transitions so the player command panel
    // recomputes "Open in new window" visibility on its next render.
    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean, newConfig: Configuration) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig)
        if (::commandPanelController.isInitialized) commandPanelController.notifyMultiWindowModeChanged()
    }

    /** S0532: lets keyboard callbacks query move availability without risking a lateinit access before setup. */
    internal fun isCommandPanelControllerReady(): Boolean = ::commandPanelController.isInitialized

    internal var isTvProfile: Boolean = false

    internal fun isTvExperience(): Boolean = isTvDevice() || isTvProfile

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (newConfig.orientation != lastAppliedOrientation) {
            lastAppliedOrientation = newConfig.orientation
            rebindLayoutForOrientation()
        }
        if (::blackScreenOverlayManager.isInitialized) {
            blackScreenOverlayManager.onHostConfigurationChanged()
        }
        if (::commandPanelController.isInitialized) commandPanelController.notifyMultiWindowModeChanged()
        commandPanelController.updateOrientation(newConfig)
        // Hardware keyboard attach/detach arrives as a configuration change - re-evaluate slot number badges.
        if (::destinationButtonsManager.isInitialized) destinationButtonsManager.refreshSlotBadges()
        // Local value: a posted block must not read `binding` after onDestroy nulls it (FMSAND-6169).
        val commandPanel = binding.topCommandPanel
        commandPanel.post { commandPanel.requestApplyInsets() }
        val mediaType = viewModel.state.value.currentFile?.type
        val isVisualMedia = mediaType == MediaType.VIDEO ||
            mediaType == MediaType.IMAGE ||
            mediaType == MediaType.GIF
        val targetMode = if (isInPipModeNow()) {
            null
        } else {
            orientationModeManager.resolve(
                isLandscape = newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE,
                isDeviceRotation = orientationModeManager.consumeQuarterTurn(
                    ContextCompat.getDisplayOrDefault(this).rotation
                ),
                followsDevice = screenRotationManager.followsDevice(),
                isVisualMedia = isVisualMedia,
                isPhotoSlideshow = viewModel.state.value.isPhotoSlideshowActive,
            )
        }
        when (targetMode) {
            PlayerDisplayMode.FULLSCREEN -> viewModel.enterFullscreenMode()
            PlayerDisplayMode.COMMAND_PANEL -> viewModel.enterCommandPanelMode()
            null -> Unit
        }
        binding.root.post {
            if (isDestroyed) return@post
            val currentFile = viewModel.state.value.currentFile ?: return@post
            if (currentFile.type != MediaType.IMAGE && currentFile.type != MediaType.GIF) return@post
            if (::imageLoadingManager.isInitialized) imageLoadingManager.reEvaluateScaleTypeOnRotation()
            binding.imageView.setImageDrawable(null)
            binding.photoView.setImageDrawable(null)
            lifecycleScope.launch(Dispatchers.Main) { displayImage(currentFile.path) }
        }
    }

    /**
     * S1549: apply the orientation-specific layout variant without a recreate - the player family
     * absorbs rotation on purpose (ADR-1: a recreate tears down the live render surface). Re-inflates
     * via [rebindContentView], re-points the stateful holders from the PlayerLayoutRebindManager
     * inventory, re-runs the binding-bound half of manager construction (owner ruling 2026-08-16,
     * strategic §6 item 5, variant A) and re-wires the listeners that died with the old tree.
     */
    private fun rebindLayoutForOrientation() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
            isInPictureInPictureMode &&
            pipManager?.isInPipMode != true
        ) {
            // Snapshot pre-PiP visibility on the outgoing tree if onConfigurationChanged arrived
            // before onPictureInPictureModeChanged(true).
            pipManager?.onPictureInPictureModeChanged(true)
        }
        // The fresh tree has no hint and the manager holding its playback pause is rebuilt below.
        touchZoneSetupManager.dismissHintOverlay()
        val outgoingRoot = binding.root
        rebindContentView()
        invalidateSafeViews()
        if (viewModel.state.value.currentFile?.type?.isDocumentFile() == true) {
            ReaderViewStateCarrier.carry(outgoingRoot, binding.root)
        }
        playerLayoutRebindManager.rebindDocumentViewers(
            binding.root,
            _pdfViewerManager,
            _epubViewerManager,
            _textViewerManager,
            _officeDocumentViewerManager,
        )
        if (isDrawOverlayManagerReady) {
            binding.photoDualSurfaceContainer?.let { container ->
                playerLayoutRebindManager.rebindDrawOverlay(
                    imageDrawOverlayManager,
                    container,
                    binding.drawOverlayToolbarStub.root,
                )
            }
        }
        _videoPlayerManager?.let { playerLayoutRebindManager.repointVideoSurface(it, binding.playerView) }
        // Re-point the screen-level holders that capture the binding (constructed once per screen).
        commandPanelController.rebind(activityBinding)
        if (::destinationButtonsManager.isInitialized) destinationButtonsManager.rebindRoot(binding.root)
        translationButtonManager.rebindRoot(binding.root)
        lyricsManager.rebindRoot(binding.root)
        if (isVideoErrorOverlayInitialized) videoErrorOverlayController.rebind()
        nowPlayingManager?.rebind(activityBinding)
        audioEmptyStateController?.rebindViews(
            binding.audioCoverArtView,
            binding.audioBarsView,
            binding.audioVideoView,
            binding.audioWaveParticleView,
        )
        // Re-create the binding-bound graph against the fresh tree, then re-point the media
        // loader at the two helpers it drives.
        playerManagerInitializer.constructBindingBoundManagers()
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N && isInPictureInPictureMode) {
            pipManager?.onPictureInPictureModeChanged(true)
        }
        mediaLoaderManager.rebind(activityBinding, imageLoadingManager, exoPlayerControlsManager)
        // Re-wire the listeners that were bound to the discarded tree.
        setupGestureDetector()
        setupToolbar()
        setupControls()
        setupCommandPanelControls()
        setupTouchZones()
        setupGoogleLensButtons()
        if (_videoPlayerManager != null) exoPlayerControlsManager.setupExoPlayerNavigationButtons()
        // Re-render what the fresh views start without (EPUB/Office move their live WebView over).
        if (viewModel.state.value.currentFile?.type == MediaType.PDF) _pdfViewerManager?.rerenderAfterRebind()
        _textViewerManager?.rerenderAfterRebind {
            updatePanelVisibility(viewModel.state.value.showCommandPanel)
        }
        // The fresh tree starts with the command panel gone, and the state observer stays silent
        // when a window reshape leaves the mode unchanged.
        uiStateCoordinator.updateUI(viewModel.state.value)
        // The music label is written only on a track change, so the fresh one would stay empty.
        if (areAudioBackgroundManagersConfigured) {
            dialogAndUiStateManager.updateBackgroundMusicTrackDisplay(backgroundMusicManager.currentTrackName)
        }
    }

    override fun setupViews() {
        setupGestureDetector()
        setupToolbar()
        setupControls()
        setupCommandPanelControls()
        setupTouchZones()
        lifecycleManager.setupBackPressHandler()
    }

    override fun observeData() = lifecycleBridge.observeData()

    internal fun exitPlayerWithAudioCheck(withTransition: Boolean = false) {
        emitTraceSection(FMS_PLAYER_BACK_NAVIGATION)
        lifecycleManager.exitPlayerWithAudioCheck(withTransition)
    }

    internal fun emitPlayerReadyTraceIfNeeded() {
        if (playerReadyTraceEmitted) return
        playerReadyTraceEmitted = true
        emitTraceSection(FMS_PLAYER_READY)
    }

    private fun emitTraceSection(sectionName: String) {
        Trace.beginSection(sectionName)
        Trace.endSection()
    }

    private fun setupGestureDetector() = gestureSetupManager.setupGestureDetector()

    private fun setupToolbar() = controlsSetupManager.setupToolbar()

    private fun setupControls() {
        controlsSetupManager.setupAllControls()
        controlsSetupManager.setupDocumentFullscreenExitButton()
    }

    private fun setupCommandPanelControls() {
        commandPanelController.setupCommandPanelControls()
        exoPlayerControlsManager.updatePlaybackOrderButtonState()
    }

    private fun setupTouchZones() = touchZoneSetupManager.setupLegacyTouchZoneListeners()

    internal fun showTouchZoneHintOverlay(type: TouchZoneHintType) =
        touchZoneSetupManager.showFirstRunHint(type)

    internal fun adjustTouchZonesForVideo(isVideo: Boolean) =
        mediaLoaderManager.adjustTouchZonesForVideo(isVideo, useTouchZones)

    internal fun updatePanelVisibility(showCommandPanel: Boolean) {
        dialogAndUiStateManager.updatePanelVisibility(showCommandPanel)
        controlsSetupManager.updateDocumentFullscreenExitButtonVisibility()
        updateSystemBarsForPlayer(showCommandPanel)
    }

    internal fun updateSystemBarsForPlayer(showCommandPanel: Boolean) {
        isExplicitFullscreenMode = systemBarsManager.updateForPlayerState(
            showCommandPanel = showCommandPanel,
            isExplicitFullscreenMode = isExplicitFullscreenMode,
            settings = currentSettings,
            isDocumentFullscreen = _pdfViewerManager?.isInFullscreenMode() == true,
            isMediaSlideshow = !showCommandPanel && viewModel.state.value.isPhotoSlideshowActive,
            isAudioSlideshowPhotoMode = audioSlideshowPhotoModeManager.isActive,
            topCommandPanel = binding.topCommandPanel
        )
    }

    internal fun updateCommandAvailability(state: PlayerViewModel.PlayerState) =
        commandPanelController.updateCommandAvailability(state)

    internal fun displayText(mediaFile: MediaFile) = mediaLoaderManager.displayText(mediaFile)

    internal fun displayImage(path: String) = mediaLoaderManager.displayImage(path)

    internal fun playVideo(path: String) = mediaLoaderManager.playVideo(path)

    internal fun updateSlideShow() = navigationManager.updateSlideshowState()

    internal fun updatePlayPauseButton() {
        val isAnimatedContent = ::mediaLoaderManager.isInitialized && mediaLoaderManager.isCurrentAnimatedContent()
        val isPaused = if (isAnimatedContent) {
            mediaLoaderManager.isAnimatedPlaybackPaused()
        } else {
            viewModel.state.value.isPaused
        }
        binding.btnPlayPause.text = if (isPaused) "▶" else "⏸"
        binding.btnPlayPauseCmd.setIconResource(if (isPaused) R.drawable.ic_play else R.drawable.ic_pause)
        binding.btnPlayPauseCmd.contentDescription = getString(
            if (isPaused) R.string.play else R.string.now_playing_pause_desc
        )
        if (_videoPlayerManager != null) {
            videoPlayerManager.getPlayer()?.playWhenReady = !viewModel.state.value.isPaused
        }
    }

    internal fun onAnimatedContentAvailabilityChanged() {
        if (isFinishing || isDestroyed) return
        if (::commandPanelController.isInitialized) {
            commandPanelController.notifyAnimatedContentChanged()
        }
        updatePlayPauseButton()
    }

    internal fun isCurrentAnimatedContent(): Boolean =
        ::mediaLoaderManager.isInitialized && mediaLoaderManager.isCurrentAnimatedContent()

    internal fun toggleAnimatedPlayback(): Boolean? {
        if (!::mediaLoaderManager.isInitialized) return null
        return mediaLoaderManager.toggleAnimatedPlayback()
    }

    internal fun clearImageMemoryCache() = lifecycleManager.clearImageMemoryCache()

    internal fun setSlideshowKeepAwake(enabled: Boolean) = lifecycleManager.setSlideshowKeepAwake(enabled)

    internal fun adjustVolume(delta: Float) {
        if (_videoPlayerManager == null) return
        val player = videoPlayerManager.getPlayer() ?: return
        val newVolume = (player.volume + delta).coerceIn(0f, 1f)
        player.volume = newVolume
        Toast.makeText(this, getString(R.string.volume_level, (newVolume * 100).toInt()), Toast.LENGTH_SHORT).show()
    }

    @Suppress("MagicNumber")
    internal fun scheduleHideControls() {
        hideControlsHandler.removeCallbacks(hideControlsRunnable)
        // S0819: in non-touch mode (D-pad/gamepad) the controls overlay is the only thing the
        // travelling focus frame can land on, so never auto-hide it there - the frame would be
        // left pointing at nothing. Touch mode keeps the original auto-hide behaviour.
        if (!binding.root.isInTouchMode) return
        val isAudioFile = viewModel.state.value.currentFile?.type == MediaType.AUDIO
        if (viewModel.state.value.showControls && !viewModel.state.value.isPaused && !isAudioFile) {
            val delayMs = viewModel.settings.value.playerPanelAutoHideSeconds.coerceIn(1, 600) * 1000L
            hideControlsHandler.postDelayed(hideControlsRunnable, delayMs)
        }
    }

    internal fun showFileInfo() = dialogAndUiStateManager.showFileInfo()

    /** S1474: about the playing channel - the work lives in the manager, exactly as [showFileInfo] does. */
    internal fun showStreamInfo() = dialogAndUiStateManager.showStreamInfo()

    internal fun isAnimatedImagePath(path: String): Boolean {
        val lowerPath = path.lowercase()
        return lowerPath.endsWith(".gif") || lowerPath.endsWith(".webp") || lowerPath.endsWith(".apng")
    }

    internal fun searchAndShowLyrics() {
        val currentFile = viewModel.state.value.currentFile
        val metadata = audioMetadataManager.getCachedMetadataFor(currentFile?.path)
        lyricsManager.searchAndShowLyrics(currentFile, metadata?.trackName, metadata?.artistName)
    }

    internal fun searchInYoutubeMusic() = audioMetadataManager.searchInYoutubeMusic()

    internal fun castCurrentMedia() {
        val currentFile = viewModel.state.value.currentFile
        if (currentFile != null && broadcastCastManager.openPickerForPlaybackUrl(this, currentFile.path)) {
            return
        }
        castMediaManager.showCastDialog(this)
        if (currentFile == null) return
        // S1558: read the crop off the backing field, never the lazy getter - casting an image must
        // not be what instantiates VideoPlayerManager.
        if (castMediaManager.isCasting) {
            val panelCrop = _videoPlayerManager?.currentPanelStereoCrop
            castMediaManager.sendCurrentMedia(currentFile, panelCrop)
        }
    }

    internal fun hideLyricsViewer() = lyricsManager.hideLyricsViewer()

    internal fun saveCurrentFrame() = saveVideoFrameManager.saveCurrentFrame()

    // ── S0106: Image crop & compress (delegate) ─────────────────────────────

    internal lateinit var cropDelegate: com.sza.fastmediasorter.ui.player.helpers.PlayerCropDelegate

    internal lateinit var immersiveModeManager: com.sza.fastmediasorter.ui.player.helpers.PlayerImmersiveModeManager

    internal fun enterImageCropMode(mode: com.sza.fastmediasorter.ui.player.helpers.ImageCropManager.CropMode) =
        cropDelegate.enterCropMode(mode)

    internal fun startCompressedCopy() = cropDelegate.startCompressedCopy()

    // ── End S0106 ────────────────────────────────────────────────────────────

    // ── S0107: Draw overlay (delegated) ────────────────────────────────────────────────
    lateinit var playerDrawingSaveHelper: com.sza.fastmediasorter.ui.player.helpers.PlayerDrawingSaveHelper
    lateinit var imageDrawOverlayManager: com.sza.fastmediasorter.ui.player.helpers.ImageDrawOverlayManager

    /** True once imageDrawOverlayManager has been constructed (Phase 02 init). */
    internal val isDrawOverlayManagerReady: Boolean get() = ::imageDrawOverlayManager.isInitialized

    // S0189: registry for deferred new-note creations (consulted by TextViewerManager on load/cancel)
    @Inject lateinit var textNoteStagingRegistry: com.sza.fastmediasorter.data.local.staging.LocalStagingRegistry

    @Inject lateinit var activeNoteDraftStore: com.sza.fastmediasorter.domain.notes.ActiveNoteDraftStore

    // S0192 Phase 05 - Google Keep export, invoked from the draw editor overflow menu.
    @Inject lateinit var drawKeepExportHelper: com.sza.fastmediasorter.ui.player.helpers.DrawKeepExportHelper

    internal fun syncDrawOverlayCurrentFile() = playerDrawingSaveHelper.syncDrawOverlayCurrentFile()

    internal fun setupDrawOverlayActionCallbacks() = playerDrawingSaveHelper.setupDrawOverlayActionCallbacks()

    internal fun setupDrawOverlaySaveCallback() = playerDrawingSaveHelper.setupDrawOverlaySaveCallback()

    internal fun setupEditModeCallbacks() {
        val cb: (com.sza.fastmediasorter.ui.player.state.PlayerImageEditMode) -> Unit = { mode ->
            viewModel.setImageEditMode(mode)
        }
        imageDrawOverlayManager.editModeCallback = cb
        imageCropManager.editModeCallback = cb
        viewModel.setImageEditMode(com.sza.fastmediasorter.ui.player.state.PlayerImageEditMode.NONE)
    }

    // ── End S0107 ─────────────────────────────────────────────────────────

    fun toggleBlackScreenOverlay() {
        if (blackScreenOverlayManager.isVisible) {
            blackScreenOverlayManager.hide()
        } else {
            blackScreenOverlayManager.show()
        }
    }

    // S0184: open a duplicate Player in a new window slot while keeping the source player alive.
    internal fun tearOffPlayer() {
        val filePath = currentFilePath ?: return
        val state = viewModel.state.value
        val newWindowId = java.util.UUID.randomUUID().toString()
        val intent = Intent(this, PlayerActivity::class.java).apply {
            putExtra("resourceId", state.resourceId)
            putExtra("initialIndex", state.currentIndex)
            putExtra("initialFilePath", filePath)
            putExtra(EXTRA_WINDOW_ID, newWindowId)
            putFileFilterExtras(this, viewModel.activeFileFilter)
            addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
        }
        startActivity(intent)
    }

    internal fun handleDeleteSuccess(deletedFilePath: String) = lifecycleManager.handleDeleteSuccess(deletedFilePath)

    internal fun showError(message: String, throwable: Throwable? = null) =
        eventHandler.showError(message, throwable)

    internal fun showErrorWithAction(message: String, actionLabel: String, onAction: () -> Unit) =
        eventHandler.showErrorWithAction(message, actionLabel, onAction)

    internal fun showFileNotFound(fileName: String) = eventHandler.showFileNotFound(fileName)

    internal fun showUnsupportedFormatError(message: String, filePath: String, isLocalFile: Boolean) =
        eventHandler.showUnsupportedFormatError(message, filePath, isLocalFile)

    internal fun isPlaybackErrorActive(): Boolean =
        (isVideoErrorOverlayInitialized && videoErrorOverlayController.isVisible) ||
            (::eventHandler.isInitialized && eventHandler.isErrorDialogShowing())

    internal fun dismissHintOverlayForError() {
        if (::touchZoneSetupManager.isInitialized && touchZoneSetupManager.isHintOverlayVisible()) {
            touchZoneSetupManager.dismissHintOverlay(resumePlayback = false)
        }
    }

    internal fun showVideoErrorOverlay(
        reason: com.sza.fastmediasorter.ui.player.helpers.VideoPlaybackErrorReason,
        filePath: String,
        isLocalFile: Boolean,
        technicalDetails: String? = null,
    ) {
        dismissHintOverlayForError()
        isVideoErrorOverlayInitialized = true
        val hasNextFile = viewModel.state.value.files.size > 1
        videoErrorOverlayController.show(
            reason = reason,
            filePath = filePath,
            isLocalFile = isLocalFile,
            hasNextFile = hasNextFile,
            technicalDetails = technicalDetails,
        )
    }

    internal fun showImageErrorOverlay(
        fileName: String,
        message: String,
        technicalDetails: String? = null,
    ) {
        dismissHintOverlayForError()
        isVideoErrorOverlayInitialized = true
        val hasNextFile = viewModel.state.value.files.size > 1
        videoErrorOverlayController.showImageError(
            fileName = fileName,
            message = message,
            hasNextFile = hasNextFile,
            technicalDetails = technicalDetails,
        )
    }

    internal fun hideVideoErrorOverlay() {
        if (isVideoErrorOverlayInitialized) videoErrorOverlayController.hide()
    }

    internal fun showSlideshowEnabledMessage() {
        val intervalSeconds = viewModel.state.value.slideShowInterval / 1000
        Toast.makeText(this, getString(R.string.slideshow_enabled_message, intervalSeconds), Toast.LENGTH_SHORT).show()
    }

    internal fun onManualSlideshowNavigation() {
        if (::slideshowResourceAvailabilityManager.isInitialized) {
            slideshowResourceAvailabilityManager.onManualNavigation()
        }
    }

    internal fun stopSlideshowDueToResourceIssue(message: String) {
        if (!viewModel.state.value.isSlideShowActive || !::navigationManager.isInitialized) return

        viewModel.setSlideShowActive(false)
        navigationManager.updateSlideshowState()
        if (::audioSlideshowPhotoModeManager.isInitialized && audioSlideshowPhotoModeManager.isActive) {
            audioSlideshowPhotoModeManager.exit()
        }
        if (::dialogAndUiStateManager.isInitialized) {
            dialogAndUiStateManager.updateSlideShowButton()
        }
        updateSystemBarsForPlayer(viewModel.state.value.showCommandPanel)
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    internal fun populateDestinationButtons() = destinationButtonsManager.populateDestinationButtons()

    /**
     * S0531: number operation slots only where a digit key exists - a TV remote or a physical keyboard.
     * Touch mode and a gamepad do not count, so a phone with no keyboard shows plain folder names. S4638.
     */
    internal fun shouldNumberOperationSlots(): Boolean = isTvDevice() || PhysicalKeyboardDetector.isPresent()

    /** S0162: Called by PlayerEventHandler when RotationSensorToggled fires. followSystem=false is guaranteed by the guard in PlayerViewModel.toggleRotationSensor(). */
    internal fun onRotationSensorToggled(sensorEnabled: Boolean) {
        screenRotationManager.apply(
            this,
            followSystem = false,
            sensorEnabled = sensorEnabled,
            hasAccelerometer = hasAccelerometer
        )
        commandPanelController.updateRotationToggleIcon(sensorEnabled)
    }

    internal fun updateAudioFormatInfo() = imageLoadingManager.updateAudioFormatInfo()

    internal fun updateTrackButtonsVisibility() {
        playbackOrderManager.applyToActivePlayer(viewModel.state.value.playbackOrderMode)
        exoPlayerControlsManager.updateTrackButtonsVisibility(
            viewModel.state.value.currentFile?.type == MediaType.VIDEO ||
                viewModel.state.value.currentFile?.type == MediaType.AUDIO
        )
        exoPlayerControlsManager.updatePlaybackOrderButtonState()
        // S0641: re-trim the on-player controls when a live video stream loads (covers the case where
        // the controller is already visible, so no visibility-change callback fires).
        exoPlayerControlsManager.applyStreamControlProfile()
    }

    internal fun prefetchNextAudio() {
        if (::mediaLoaderManager.isInitialized) mediaLoaderManager.prefetchNextAudio()
    }

    internal fun handleMediaLoadErrorAndSkip() {
        Toast.makeText(this, getString(R.string.error_loading_media), Toast.LENGTH_SHORT).show()
        // In slideshow mode the player must continue without interruption. If isPaused=true reached this point (e.g., a background/resume lifecycle race before the toggle-reversal in onResumeWithViews() completes), force-unpause so the next file gets playWhenReady=true.
        if (viewModel.state.value.isSlideShowActive && viewModel.state.value.isPaused) {
            viewModel.setPaused(false)
        }
        navigationManager.skipAfterLoadError()
    }

    internal fun releasePlayer() {
        if (_videoPlayerManager != null) videoPlayerManager.releasePlayer()
    }

    internal fun stopVideoPlayback() = lifecycleManager.stopVideoPlayback()

    /**
     * S0289 §2.2 / S0819: initial focus target on a non-touch open.
     *
     * `btnPlayPause` lives inside `controlsOverlay`, which is `gone` by default and only shown when
     * `PlayerState.showControls` is true and the current media does not use touch zones. Focusing a
     * `gone` view is a silent no-op, so before returning the button we make the overlay visible on a
     * non-touch open (unless the media is touch-zone driven, e.g. images, where the overlay is
     * intentionally suppressed and there is nothing to force-show). Visibility is set both on the
     * `PlayerState` (so a following `updateUI` keeps it, and S0819's non-touch auto-hide guard leaves
     * it up) and synchronously on the view (so the immediate `requestFocus()` in BaseActivity finds a
     * focusable target on the very first pass).
     */
    override fun getInitialFocusView(): View? {
        if (!binding.root.isInTouchMode && !useTouchZones) {
            if (!viewModel.state.value.showControls) viewModel.toggleControls()
            binding.controlsOverlay.isVisible = true
        }
        return binding.btnPlayPause
    }

    private val lifecycleBridge by lazy { PlayerActivityLifecycleBridge(this) }

    override fun onPause() {
        super.onPause()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode) {
            // Playback goes on, but the process can be killed from the small window: keep the resume point.
            lifecycleManager.saveCurrentPlaybackPosition()
            return
        }
        if (::altEngineFallbackManager.isInitialized && altEngineFallbackManager.isFallbackActive) {
            altEngineFallbackManager.pause()
        }
        lifecycleBridge.onPause()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // Audio has nothing to show in the window - the PiP button is hidden for it as well.
        val isAudio = viewModel.state.value.currentFile?.type == MediaType.AUDIO
        pipManager?.onUserLeaveHint(currentSettings?.enablePictureInPicture == true && !isAudio)
    }

    // Single-arg override kept for legacy minSdk 23: on API 24-25 the framework calls only this
    // signature (two-arg added in API 26), so migrating away would drop PiP handling on those devices.
    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode)
        pipManager?.onPictureInPictureModeChanged(isInPictureInPictureMode)
        if (isVideoErrorOverlayInitialized) videoErrorOverlayController.rebind()
        if (!isInPictureInPictureMode) {
            if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                // Closing PiP with its X button can dispatch onStop while isInPictureInPictureMode is still true,
                // skipping VideoPlayerLifecycleHelper.onStop(). Release the player and finish the activity here.
                Timber.d("PlayerActivity: PiP window dismissed while stopped - releasing player and finishing")
                // Closing the window is an explicit exit, so the next launch must not reopen the file.
                viewModel.clearResumeState()
                _videoPlayerManager?.releasePlayer()
                if (::broadcastEnd.isInitialized) broadcastEnd.onPipDismissed()
                finish()
            } else {
                if (::broadcastEnd.isInitialized) {
                    broadcastEnd.onPipExpanded(this)
                }
                val state = viewModel.state.value
                if (::dialogAndUiStateManager.isInitialized) {
                    updatePanelVisibility(state.showCommandPanel)
                }
                if (::commandPanelController.isInitialized) {
                    updateCommandAvailability(state)
                }
                if (state.currentFile?.type == MediaType.VIDEO) {
                    binding.playerView.showController()
                    if (::controlsSetupManager.isInitialized) {
                        controlsSetupManager.updateDocumentFullscreenExitButtonVisibility()
                    }
                }
            }
        }
    }

    internal fun stopTranslation() = imageTranslationManager.stopTranslation()

    internal fun translateCurrentImage() = imageTranslationManager.translateCurrentImage()

    internal fun extractTextFromCurrentImage() =
        imageOcrManager.extractTextFromCurrentImage(viewModel.state.value.currentFile)

    override fun onResumeWithViews() {
        lifecycleBridge.onResumeWithViews()
        if (::altEngineFallbackManager.isInitialized && altEngineFallbackManager.isFallbackActive) {
            altEngineFallbackManager.resume()
        }
    }

    /** S0021: reconcile FPS overlay visibility against settings + current file type. Open: only visible when `playerShowFps` is on AND current file is VIDEO. */
    internal fun updatePlayerFpsOverlay() {
        val show = viewModel.settings.value.playerShowFps &&
            viewModel.state.value.currentFile?.type == MediaType.VIDEO
        binding.tvPlayerFpsOverlay.isVisible = show
        if (show) playerFpsMeter.start() else playerFpsMeter.stop()
    }

    private val inputDispatcher by lazy { PlayerInputDispatcher(this) }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean =
        inputDispatcher.onKeyDown(keyCode, event) { kc, ev -> super.onKeyDown(kc, ev) }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        inputDispatcher.dispatchKeyEvent(event) { super.dispatchKeyEvent(it) }

    // Transport owns directional keys via PlayerInputDispatcher (seek / volume / chapter); the base
    // container-focus guard must not steal them onto a control. S0506.
    override fun shouldGuardContainerFocus(): Boolean = false

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean =
        inputDispatcher.dispatchGenericMotionEvent(event) { super.dispatchGenericMotionEvent(it) }

    // Transport routes stick/trigger motion through PlayerInputDispatcher (seek / volume); the
    // shared gamepad navigation layer must not also move focus here. S0508.
    override fun shouldHandleGamepadNavigation(): Boolean = false

    fun advanceAudioBackgroundPhoto() = audioSlideshowPhotoModeManager.advancePhoto()

    internal fun updateAudioSlideshowCurrentSongLabel() = audioSlideshowPhotoModeManager.updateCurrentSongLabel()

    override fun onDestroy() {
        if (::slideshowResourceAvailabilityManager.isInitialized) {
            slideshowResourceAvailabilityManager.cleanup()
        }
        if (::eventHandler.isInitialized) eventHandler.onDestroy()
        slideshowControlsOverlayManager.release()
        if (isPlayerFileOperationQueueInitialized) playerFileOperationQueue.shutdown()
        if (::altEngineFallbackManager.isInitialized) {
            altEngineFallbackManager.release()
        }
        lifecycleManager.onDestroy()
        // Exits that bypass the finish funnel (direct finish, PiP close, system) still apply the
        // cleanup mode; ASK keeps the copy because no screen is left to ask on.
        if (isFinishing) viewModel.requestCleanupIfNeeded(allowPrompt = false)
        super.onDestroy()
    }

    internal fun tryAltEngineFallback(
        file: com.sza.fastmediasorter.domain.model.MediaFile,
        uri: android.net.Uri,
        startPositionMs: Long
    ): Boolean {
        val ready = ::altEngineFallbackManager.isInitialized && altEngineFallbackManager.canFallback(file)
        if (!ready) {
            offerAltEngineDownload(file, uri, startPositionMs)
            return false
        }

        stopExoPlayerForAltEngineFallback()
        binding.playerView.visibility = android.view.View.GONE

        return altEngineFallbackManager.tryFallback(
            file = file,
            uri = uri,
            startPositionMs = startPositionMs,
            stubOverride = binding.altEngineViewStub,
            onSuccess = {
                hideVideoErrorOverlay()
                timber.log.Timber.i("PlayerActivity: alt engine fallback started successfully")
            },
            onError = { msg ->
                timber.log.Timber.e("PlayerActivity: alt engine fallback error: %s", msg)
            }
        )
    }

    /**
     * S1971: the one moment the user can be told the module exists.
     *
     * The alt engine has no settings toggle - it is reached only here, after the primary player has
     * already failed - so a file it would play after a download is otherwise reported as a plain
     * playback error and the capability stays invisible forever.
     */
    private fun offerAltEngineDownload(
        file: com.sza.fastmediasorter.domain.model.MediaFile,
        uri: android.net.Uri,
        startPositionMs: Long
    ) {
        if (!::altEngineFallbackManager.isInitialized || !::deliveryEnableInterceptor.isInitialized) return
        val set = altEngineFallbackManager.pendingInstallSetFor(file) ?: return
        deliveryEnableInterceptor.requireInstalled(
            activity = this,
            set = set,
            // Re-ask the manager instead of calling tryAltEngineFallback unconditionally: that method
            // routes an unavailable engine straight back here, and a capability that reports installed
            // while the engine still refuses the file would loop between the two forever.
            onReady = {
                if (altEngineFallbackManager.canFallback(file)) {
                    tryAltEngineFallback(file, uri, startPositionMs)
                }
            }
        )
    }

    private fun stopExoPlayerForAltEngineFallback() {
        if (_videoPlayerManager != null) {
            try {
                videoPlayerManager.exoPlayer?.let { player ->
                    player.stop()
                    player.clearVideoSurface()
                }
            } catch (e: IllegalStateException) {
                timber.log.Timber.e(e, "PlayerActivity: error stopping exoPlayer for fallback")
            }
        }
    }

    private fun setupGoogleLensButtons() = googleLensButtonsManager.setupButtons()

    internal fun shareCurrentFileToGoogleLens() = shareManager.shareCurrentFileToGoogleLens()

    internal fun isOverlayBlocking(): Boolean =
        safeViews.translationOverlay.isVisible ||
            binding.translationLensOverlay.isVisible ||
            safeViews.textViewerContainer.isVisible ||
            safeViews.lyricsViewerContainer.isVisible

    internal fun getTouchZonesEnabled(): Boolean = useTouchZones

    internal fun isInAudioSlideshowPhotoMode(): Boolean = audioSlideshowPhotoModeManager.isActive

    /** Called by ImageLoadingManager when audio metadata is loaded from the online source. */
    fun onAudioMetadataLoaded(
        metadata: com.sza.fastmediasorter.domain.model.AudioMetadata,
        originatingPath: String
    ) {
        val current = viewModel.state.value.currentFile
        if (current == null || current.path != originatingPath) {
            return
        }
        audioMetadataManager.onMetadataLoaded(metadata, current)
    }

    // ── PlayerActionHost (S0393) ──────────────────────────────────────────────
    // Adapter over the existing binding/VM so type-specific delegates consume the seam, not this
    // Activity. Behaviour-preserving: these members mirror what the in-app delegates already read.

    override val hostActivity: AppCompatActivity get() = this
    override val hostScope: LifecycleCoroutineScope get() = lifecycleScope
    override val actionCurrentFile: MediaFile? get() = viewModel.state.value.currentFile
    override val actionCurrentResource: MediaResource? get() = viewModel.state.value.resource
    override val overlayMountTarget: ViewGroup get() = activityBinding.mediaContentArea
    override val imagePinchTarget: View get() = activityBinding.photoView

    // Only the visible photoView carries a live zoom/pan matrix; when the non-zoomable imageView is the
    // active surface, photoView may still hold a stale drawable, so report an empty rect to fall back to
    // the legacy full-view crop mapping.
    override fun imageDisplayRect(): RectF =
        if (activityBinding.photoView.isVisible) (activityBinding.photoView.displayRect ?: RectF()) else RectF()

    // The crop overlay maps its selection through imageDisplayRect(), so the zoomable photoView keeps its
    // current zoom/pan (WYSIWYG). Only the non-zoomable imageView is normalized (its crop uses the legacy
    // full-view mapping).
    override fun prepareImageSurfacesForCrop() {
        activityBinding.imageView.scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
    }
    override val displayedBitmap: Bitmap? get() = viewModel.currentDisplayedBitmap

    override fun reloadCurrentImageInPlace() {
        if (isMediaLoaderManagerInitialized) mediaLoaderManager.reloadCurrentImage()
    }

    override fun onFileSavedInFolder(savedPath: String) {
        // Named before the jump: the jump needs a list reload that may finish late or never match a filtered list.
        Toast.makeText(this, savedCopyText(savedPath), Toast.LENGTH_LONG).show()
        val currentParent = viewModel.state.value.currentFile?.path?.substringBeforeLast('/') ?: ""
        val savedParent = savedPath.substringBeforeLast('/')
        if (currentParent.isNotEmpty() && currentParent == savedParent) {
            viewModel.reloadFiles()
            lifecycleScope.launch {
                val files = withTimeoutOrNull(10_000L) {
                    viewModel.state.map { it.files }.distinctUntilChanged()
                        .first { fs -> fs.any { it.path == savedPath } }
                }
                val idx = files?.indexOfFirst { it.path == savedPath } ?: -1
                if (idx >= 0) viewModel.jumpToIndex(idx, manual = true)
            }
        }
    }

    // ── PlayerHostCapabilities ────────────────────────────────────────────────

    override val supportsListNavigation: Boolean = true
    override val supportsSlideshow: Boolean = true
    override val supportsPersistentAudio: Boolean = true
    override val supportsCast: Boolean = true
    override val supportsCommandPanelFolding: Boolean = true

    override val currentMediaFile: StateFlow<MediaFile?> by lazy {
        viewModel.state.map { it.currentFile }
            .stateIn(lifecycleScope, SharingStarted.Eagerly, viewModel.state.value.currentFile)
    }

    override val currentMediaType: StateFlow<MediaType?> by lazy {
        viewModel.state.map { it.currentFile?.type }
            .stateIn(lifecycleScope, SharingStarted.Eagerly, viewModel.state.value.currentFile?.type)
    }

    override val stereoMode: StateFlow<StereoMode> get() = viewModel.stereoMode
    override val detectedStereoMode: StateFlow<StereoMode> get() = viewModel.detectedStereoMode

    // S0763: gate the dialog's "3D" section on the 3D/VR master toggle (hot settings StateFlow).
    override val is3dVrEnabled: Boolean get() = !viewModel.settings.value.disable3dVr

    override val activeSourceIsStream: Boolean
        get() = _videoPlayerManager?.activeSourceIsStream == true

    override val activeSourceIsLive: Boolean
        get() = _videoPlayerManager?.isActiveSourceLive() == true

    override val supportsColorAdjustmentForActiveSource: Boolean
        get() = !activeSourceIsStream

    override fun setStereoMode(mode: StereoMode) {
        viewModel.setStereoMode(mode)
    }
    override fun rememberStereoModeForCurrentFile(mode: StereoMode) = viewModel.rememberStereoModeForCurrentFile(mode)

    override val videoPlayerHandle: VideoPlayerHandle get() = playerActivityVideoHandle

    private val playerActivityVideoHandle: VideoPlayerHandle by lazy {
        PlayerActivityVideoHandle(
            videoPlayerManagerProvider = { _videoPlayerManager },
            audioPlayerProvider = { audioServiceController?.player },
            isAudioServiceActive = { isAudioServiceActive },
        )
    }

    override val isAudioServiceActive: Boolean
        get() = isMediaLoaderManagerInitialized && mediaLoaderManager.isServiceAudioActive

    // S2907: route to the player that actually owns the audio path. When the background
    // AudioPlaybackService is active its MediaController is the live player; otherwise the
    // ExoPlayer inside VideoPlayerManager. Matches the split PlayerActivityVideoHandle uses
    // for playback speed.
    override fun getPlayerVolume(): Float {
        val player = if (isAudioServiceActive) {
            audioServiceController?.player
        } else {
            _videoPlayerManager?.getPlayer()
        }
        return player?.volume ?: 1f
    }

    override fun setPlayerVolume(volume: Float) {
        val player = if (isAudioServiceActive) {
            audioServiceController?.player
        } else {
            _videoPlayerManager?.getPlayer()
        }
        player?.volume = volume
    }

    override fun showMessage(message: String) = viewModel.showMessage(message)

    // Handled internally: PlayerDeleteUndoCoordinator advances the file list or emits FinishActivity.
    override fun requestFinishAfterDelete() = Unit

    // S0995: apply the session frame rotation to whichever surface is live. The video handle re-composes
    // the effect chain (no-op without an active video); the image manager rotates the visible image view.
    // Both paths are safe to call regardless of the current media type.
    internal fun applyContentRotation(angleDegrees: Int) {
        videoPlayerHandle.setContentRotationDegrees(angleDegrees)
        if (::imageLoadingManager.isInitialized) imageLoadingManager.applyRotation(angleDegrees)
    }

    internal fun syncPlaybackOrderForCurrentResource(state: PlayerViewModel.PlayerState): Boolean =
        playbackOrderManager.syncForCurrentResource(state)

    internal fun onPlaybackOrderClicked() = playbackOrderManager.onPlaybackOrderClicked()

    internal fun onStreamFrameIngested(url: String) {
        setResult(
            Activity.RESULT_OK,
            Intent().putExtra(EXTRA_STREAM_THUMBNAIL_URL, url),
        )
    }

    /**
     * LIVE-BROADCAST item M: a protected broadcast refused the stream. Retrying cannot help, so the player closes and
     * tells the streams list, which owns the row and asks for the password.
     */
    internal fun finishForBroadcastPassword() {
        Toast.makeText(this, R.string.broadcast_password_protected, Toast.LENGTH_LONG).show()
        setResult(Activity.RESULT_OK, Intent().putExtra(EXTRA_BROADCAST_PASSWORD_REQUIRED, true))
        finish()
    }

    companion object {
        private const val FMS_PLAYER_READY = "FMS_PLAYER_READY"
        private const val FMS_PLAYER_BACK_NAVIGATION = "FMS_PLAYER_BACK_NAVIGATION"

        // S0242 Phase 02: the legacy "modified files" intent extra was removed - the Browse Reconciler reads the MutationJournal independently on its onResume. S0028: per-window resume state isolation
        const val EXTRA_WINDOW_ID = "extra_window_id"

        // S0159: pre-activate draw overlay mode when launched from Browse overflow menu
        const val EXTRA_ACTIVATE_DRAW_MODE = "activate_draw_mode"

        // S0189: open text file directly in edit mode (create-text-note flow)
        const val EXTRA_TEXT_EDIT_MODE_ON_OPEN = "s0189_edit_mode_on_open"

        // S0026: detected stereo mode hint. Browse fills this when opening media; the flat player primes PlayerStereoModeCoordinator with this value before applying user-settings, so the route decision sees the actual file format instead of the default MONO.
        const val EXTRA_DETECTED_STEREO_MODE = "extra_detected_stereo_mode"

        // S0289: last-played resource id propagated back to MainActivity on player exit so focus restores to the corresponding list row (not just the launch resource). Future extension: MainActivity may consume this via onActivityResult if the launch path is migrated from startActivity to ActivityResultLauncher.
        const val EXTRA_LAST_PLAYED_RESOURCE_ID = "s0289_last_played_resource_id"

        // S0694: open a live video stream straight into fullscreen. Set by the Streams launch path;
        // honoured once on first layout (see initEnterFullscreenOnLaunch).
        const val EXTRA_ENTER_FULLSCREEN = "extra_enter_fullscreen"

        // S2230: enter Picture-in-Picture once playback first reaches READY. Set by the launcher
        // stream window's PiP overlay button - the cell is a view, not an activity, so the system
        // PiP window must be hosted by the player activity it opens.
        const val EXTRA_ENTER_PIP_ON_READY = "extra_enter_pip_on_ready"
        const val EXTRA_STREAM_THUMBNAIL_URL = "extra_stream_thumbnail_url"
        const val EXTRA_BROADCAST_PASSWORD_REQUIRED = "extra_broadcast_password_required"
        const val EXTRA_FILTER_NAME_CONTAINS = "filterNameContains"
        const val EXTRA_FILTER_MIN_DATE = "filterMinDate"
        const val EXTRA_FILTER_MAX_DATE = "filterMaxDate"
        const val EXTRA_FILTER_MIN_SIZE_MB = "filterMinSizeMb"
        const val EXTRA_FILTER_MAX_SIZE_MB = "filterMaxSizeMb"
        const val EXTRA_FILTER_MEDIA_TYPES = "filterMediaTypes"
        const val EXTRA_FILTER_SHOW_SYSTEM_FOLDERS = "filterShowSystemFolders"

        internal fun putFileFilterExtras(intent: Intent, fileFilter: FileFilter?) {
            val active = fileFilter?.takeUnless { it.isEmpty() } ?: return
            active.nameContains?.takeIf { it.isNotBlank() }?.let {
                intent.putExtra(EXTRA_FILTER_NAME_CONTAINS, it)
            }
            active.minDate?.let { intent.putExtra(EXTRA_FILTER_MIN_DATE, it) }
            active.maxDate?.let { intent.putExtra(EXTRA_FILTER_MAX_DATE, it) }
            active.minSizeMb?.let { intent.putExtra(EXTRA_FILTER_MIN_SIZE_MB, it) }
            active.maxSizeMb?.let { intent.putExtra(EXTRA_FILTER_MAX_SIZE_MB, it) }
            active.mediaTypes?.takeIf { it.isNotEmpty() }?.let { types ->
                intent.putStringArrayListExtra(EXTRA_FILTER_MEDIA_TYPES, ArrayList(types.map { it.name }))
            }
            if (active.showSystemFolders) {
                intent.putExtra(EXTRA_FILTER_SHOW_SYSTEM_FOLDERS, true)
            }
        }

        internal fun readFileFilter(savedStateHandle: SavedStateHandle): FileFilter? {
            val nameContains = savedStateHandle.get<String>(EXTRA_FILTER_NAME_CONTAINS)?.takeIf { it.isNotBlank() }
            val minDate = savedStateHandle.get<Long>(EXTRA_FILTER_MIN_DATE)
            val maxDate = savedStateHandle.get<Long>(EXTRA_FILTER_MAX_DATE)
            val minSizeMb = savedStateHandle.get<Float>(EXTRA_FILTER_MIN_SIZE_MB)
            val maxSizeMb = savedStateHandle.get<Float>(EXTRA_FILTER_MAX_SIZE_MB)
            val mediaTypes = savedStateHandle.get<ArrayList<String>>(EXTRA_FILTER_MEDIA_TYPES)
                ?.mapNotNull { raw -> runCatching { MediaType.valueOf(raw) }.getOrNull() }
                ?.toSet()
                ?.takeIf { it.isNotEmpty() }
            val showSystemFolders = savedStateHandle.get<Boolean>(EXTRA_FILTER_SHOW_SYSTEM_FOLDERS) == true
            val filter = FileFilter(
                nameContains = nameContains,
                minDate = minDate,
                maxDate = maxDate,
                minSizeMb = minSizeMb,
                maxSizeMb = maxSizeMb,
                mediaTypes = mediaTypes,
                showSystemFolders = showSystemFolders,
            )
            return filter.takeUnless { it.isEmpty() }
        }

        fun createIntent(
            context: Context,
            resourceId: Long,
            initialIndex: Int = 0,
            skipAvailabilityCheck: Boolean = false,
            initialFilePath: String? = null,
            isPlaying: Boolean? = null,
            isSlideshowEnabled: Boolean = false,
            shuffleOnStart: Boolean = false,
            detectedStereoMode: StereoMode? = null,
            windowId: String? = null,
            enterFullscreen: Boolean = false,
        ): Intent {
            // S0241 Phase 03: VR runtime detached from main player entry-point - every flavor now
            // routes to the flat PlayerActivity directly.
            return Intent(context, PlayerActivity::class.java).apply {
                putExtra("resourceId", resourceId)
                putExtra("initialIndex", initialIndex)
                putExtra("skipAvailabilityCheck", skipAvailabilityCheck)
                initialFilePath?.let { putExtra("initialFilePath", it) }
                isPlaying?.let { putExtra("resumeIsPlaying", it) }
                if (isSlideshowEnabled) putExtra("resumeSlideshowEnabled", true)
                if (shuffleOnStart) putExtra("shuffleOnStart", true)
                detectedStereoMode?.let { putExtra(EXTRA_DETECTED_STEREO_MODE, it.name) }
                windowId?.let { putExtra(EXTRA_WINDOW_ID, it) }
                if (enterFullscreen) putExtra(EXTRA_ENTER_FULLSCREEN, true)
                // A screen already let into this source vouches for it, so the PIN is asked once per session.
                (context as? SourcePinProofHost)?.sourcePinProofFor(resourceId)
                    ?.let { putExtra(SourcePinProofs.EXTRA_PROOF, it) }
            }
        }

        /** Alias for [createIntent] kept so call-sites that explicitly want the flat-panel 2D entry-point remain searchable. Historically (S0019/S0038) bypassed `BuildConfig.PLAYER_ACTIVITY_CLASS` to escape a VR clone-window regression; after S0241 Phase 03 the per-flavor override is gone. */
        fun createPanelIntent(
            context: Context,
            resourceId: Long,
            initialIndex: Int = 0,
            skipAvailabilityCheck: Boolean = false,
            initialFilePath: String? = null,
            isPlaying: Boolean? = null,
            isSlideshowEnabled: Boolean = false,
            shuffleOnStart: Boolean = false,
            detectedStereoMode: StereoMode? = null,
            windowId: String? = null,
            enterFullscreen: Boolean = false,
        ): Intent = createIntent(
            context, resourceId, initialIndex, skipAvailabilityCheck, initialFilePath,
            isPlaying, isSlideshowEnabled, shuffleOnStart, detectedStereoMode, windowId,
            enterFullscreen,
        )
    }
}
