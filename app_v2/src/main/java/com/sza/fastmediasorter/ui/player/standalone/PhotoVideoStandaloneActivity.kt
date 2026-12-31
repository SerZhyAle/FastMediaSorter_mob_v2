package com.sza.fastmediasorter.ui.player.standalone

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.RectF
import android.net.Uri
import android.os.Build
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.PopupMenu
import androidx.core.graphics.drawable.toBitmap
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.children
import androidx.core.view.isInvisible
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleCoroutineScope
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.Player
import androidx.media3.ui.PlayerView
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.cache.UnifiedFileCache
import com.sza.fastmediasorter.core.capability.CapabilityAvailability
import com.sza.fastmediasorter.core.capability.MediaCapabilities
import com.sza.fastmediasorter.core.storage.fillInsertedRow
import com.sza.fastmediasorter.core.ui.BaseActivity
import com.sza.fastmediasorter.core.ui.SelfManagedScreenOrientation
import com.sza.fastmediasorter.data.cloud.CloudFileOperationHandler
import com.sza.fastmediasorter.data.cloud.DropboxClient
import com.sza.fastmediasorter.data.cloud.GoogleDriveRestClient
import com.sza.fastmediasorter.data.cloud.OneDriveRestClient
import com.sza.fastmediasorter.data.network.FtpFileOperationHandler
import com.sza.fastmediasorter.data.network.SftpFileOperationHandler
import com.sza.fastmediasorter.data.network.SmbClient
import com.sza.fastmediasorter.data.network.SmbFileOperationHandler
import com.sza.fastmediasorter.data.remote.ftp.FtpClient
import com.sza.fastmediasorter.data.remote.sftp.SftpClient
import com.sza.fastmediasorter.databinding.ActivityStandalonePhotoVideoBinding
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.StereoMode
import com.sza.fastmediasorter.ui.dialog.ImageEditDialog
import com.sza.fastmediasorter.ui.player.DefaultPlayerProbe
import com.sza.fastmediasorter.ui.player.PlaybackControlDialogFragment
import com.sza.fastmediasorter.ui.player.StandalonePlayerViewModel
import com.sza.fastmediasorter.ui.player.VideoTrackSelectionManager
import com.sza.fastmediasorter.ui.player.contracts.PlayerActionHost
import com.sza.fastmediasorter.ui.player.contracts.PlayerHostCapabilities
import com.sza.fastmediasorter.ui.player.contracts.VideoPlayerHandle
import com.sza.fastmediasorter.ui.player.helpers.ImageCropManager
import com.sza.fastmediasorter.ui.player.helpers.ImageWriteConsentManager
import com.sza.fastmediasorter.ui.player.helpers.PendingWriteConsent
import com.sza.fastmediasorter.ui.player.helpers.PhotoVideoStandaloneVideoHandle
import com.sza.fastmediasorter.ui.player.helpers.PlayerCropDelegate
import com.sza.fastmediasorter.ui.player.helpers.PlayerKeyboardHandler
import com.sza.fastmediasorter.ui.player.helpers.ScreenRotationManager
import com.sza.fastmediasorter.ui.player.helpers.StandaloneFileOperationsHandler
import com.sza.fastmediasorter.ui.player.helpers.StandaloneFullscreenManager
import com.sza.fastmediasorter.ui.player.helpers.StandaloneKeyboardManager
import com.sza.fastmediasorter.ui.player.helpers.StandalonePlayerSettingsManager
import com.sza.fastmediasorter.ui.player.helpers.StandaloneVideoControlsManager
import com.sza.fastmediasorter.ui.player.helpers.StandaloneVideoTouchDelegate
import com.sza.fastmediasorter.ui.player.helpers.StandaloneViewManager
import com.sza.fastmediasorter.ui.player.helpers.StillImageZoomManager
import com.sza.fastmediasorter.ui.player.helpers.WriteConsentKind
import com.sza.fastmediasorter.ui.player.helpers.drawEditorRefusalHint
import com.sza.fastmediasorter.ui.player.print.PrintDispatchActivity
import com.sza.fastmediasorter.util.CaptureFileNamer
import com.sza.fastmediasorter.util.image.savedCopyText
import com.sza.fastmediasorter.util.showBoundTo
import com.sza.fastmediasorter.utils.UserActionLogger
import com.sza.fastmediasorter.utils.applyTopSystemBarInsetMargin
import com.sza.fastmediasorter.utils.collectOnLifecycle
import com.sza.fastmediasorter.utils.getStatusBarHeightSafe
import dagger.Lazy
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.FileOutputStream
import javax.inject.Inject

private const val PRINT_TEMP_PNG_QUALITY = 100
private const val FRAMES_RELATIVE_PATH = "Pictures/Frames"

/**
 * S0380: specialized standalone activity for image/gif/video files opened from external intents.
 * Inflates a trimmed layout (no pdf/epub/text/audio-cover/office view hierarchies) and drives only
 * the image/gif/video paths of the shared [StandaloneViewManager] (ADR-2 Unified Playback Logic).
 * Audio is a separate lane: an audio URI is rejected with the unsupported-format toast.
 * File operations / favourite reuse the shared standalone helpers + ViewModel.
 */
@SuppressLint("UnsafeIntentLaunch")
@AndroidEntryPoint
class PhotoVideoStandaloneActivity :
    BaseActivity<ActivityStandalonePhotoVideoBinding>(),
    PlayerHostCapabilities,
    PlayerActionHost,
    SelfManagedScreenOrientation,
    com.sza.fastmediasorter.core.share.SharePrintHost {

    private val viewModel: StandalonePlayerViewModel by viewModels()

    private val batchDeleteLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result -> fileOperations.handleBatchDeleteResult(result.resultCode == RESULT_OK) }

    private val recoverableDeleteLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result -> fileOperations.handleRecoverableDeleteResult(result.resultCode == RESULT_OK) }

    override val imageWriteConsentManager = ImageWriteConsentManager(
        activity = this,
        ioDispatcherProvider = { standaloneHostFactory.ioDispatcher },
        callback = createImageWriteConsentCallback(),
    )

    private var activeImageEditDialog: ImageEditDialog? = null

    private fun runWhenMediaReady(action: () -> Unit) {
        if (viewModel.state.value.mediaFile != null) {
            action()
            return
        }
        lifecycleScope.launch {
            viewModel.state.first { it.mediaFile != null || it.errorMessage != null }
            action()
        }
    }

    private fun createImageWriteConsentCallback() = object : ImageWriteConsentManager.Callback {
        override fun onOverwriteSucceeded(request: PendingWriteConsent, bytes: ByteArray) {
            when (request.kind) {
                WriteConsentKind.STANDALONE_DRAW -> {
                    Toast.makeText(
                        this@PhotoVideoStandaloneActivity,
                        R.string.draw_save_ok_toast,
                        Toast.LENGTH_SHORT,
                    ).show()
                    val helper = drawSaveHelper
                    if (helper != null) {
                        helper.onWriteConsentFinished(request.closeAfterSave)
                    } else if (request.closeAfterSave) {
                        finish()
                    }
                    runWhenMediaReady { viewModel.state.value.mediaFile?.let { viewManager.reloadImage(it) } }
                }
                WriteConsentKind.IMAGE_EDIT -> {
                    activeImageEditDialog?.takeIf { it.isShowing }?.dismiss()
                    activeImageEditDialog = null
                    imageEditFactory.applyImageEditPlan.recordEditStat()
                    Toast.makeText(
                        this@PhotoVideoStandaloneActivity,
                        R.string.toast_image_edits_applied,
                        Toast.LENGTH_SHORT,
                    ).show()
                    runWhenMediaReady { viewModel.state.value.mediaFile?.let { viewManager.reloadImage(it) } }
                }
                WriteConsentKind.CROP -> {
                    runWhenMediaReady {
                        pendingShareAfterCrop = request.pendingShareAfterCrop
                        cropDelegate.onWriteConsentOverwriteSucceeded()
                    }
                }
                WriteConsentKind.PLAYER_DRAW -> Unit
            }
        }

        override fun onCopySaved(request: PendingWriteConsent, savedPath: String, bytes: ByteArray) {
            when (request.kind) {
                WriteConsentKind.STANDALONE_DRAW -> {
                    Toast.makeText(
                        this@PhotoVideoStandaloneActivity,
                        savedCopyText(savedPath),
                        Toast.LENGTH_LONG,
                    ).show()
                    val helper = drawSaveHelper
                    if (helper != null) {
                        helper.onWriteConsentFinished(request.closeAfterSave)
                    } else if (request.closeAfterSave) {
                        finish()
                    }
                }
                WriteConsentKind.IMAGE_EDIT -> {
                    activeImageEditDialog?.takeIf { it.isShowing }?.dismiss()
                    activeImageEditDialog = null
                    imageEditFactory.applyImageEditPlan.recordEditStat()
                    runWhenMediaReady { onFileSavedInFolder(savedPath) }
                }
                WriteConsentKind.CROP -> {
                    runWhenMediaReady {
                        pendingShareAfterCrop = request.pendingShareAfterCrop
                        cropDelegate.onWriteConsentCopySaved(savedPath)
                    }
                }
                WriteConsentKind.PLAYER_DRAW -> Unit
            }
        }

        override fun onCancelled(request: PendingWriteConsent) {
            if (request.kind == WriteConsentKind.CROP) {
                cropDelegate.onWriteConsentCancelled()
            }
        }
    }

    // S0610: custom-path («..») destination for Copy/Move. The manager keeps the pending operation in
    // saved state, so a tree picked after process death is still copied or moved into.
    private val customPathPicker =
        StandaloneCustomPathPickManager(this, { viewModel.state }) { op, source, treeUri, label ->
            val isMove = op == com.sza.fastmediasorter.domain.model.FileOperationType.MOVE
            fileOperations.transferToPath(source, treeUri, label, isMove)
        }

    // Standalone opens local/content URIs far more often than network paths, so these heavy
    // collaborators stay behind dagger.Lazy until a network-only flow actually needs them.
    @Inject lateinit var smbClient: Lazy<SmbClient>

    @Inject lateinit var dimHeadingProvider: Lazy<com.sza.fastmediasorter.ui.common.widget.DimHeadingProvider>

    @Inject lateinit var sftpClient: Lazy<SftpClient>

    @Inject lateinit var ftpClient: Lazy<FtpClient>

    @Inject lateinit var googleDriveClient: Lazy<GoogleDriveRestClient>

    @Inject lateinit var dropboxClient: Lazy<DropboxClient>

    @Inject lateinit var oneDriveClient: Lazy<OneDriveRestClient>

    @Inject lateinit var smbFileOperationHandler: Lazy<SmbFileOperationHandler>

    @Inject lateinit var sftpFileOperationHandler: Lazy<SftpFileOperationHandler>

    @Inject lateinit var ftpFileOperationHandler: Lazy<FtpFileOperationHandler>

    @Inject lateinit var cloudFileOperationHandler: Lazy<CloudFileOperationHandler>

    @Inject lateinit var unifiedCache: Lazy<UnifiedFileCache>

    @Inject lateinit var imageClipboardWriter: com.sza.fastmediasorter.core.clipboard.ImageClipboardWriter

    @Inject lateinit var keyBindingManager: com.sza.fastmediasorter.core.input.KeyBindingManager

    // S1114: standalone VR entry (this host has no VR badge; the transport-row button uses this).
    @Inject lateinit var vrCinemaLaunchManager:
        com.sza.fastmediasorter.ui.player.helpers.StandaloneVrCinemaLaunchManager

    @Inject lateinit var sendToMenuManager: com.sza.fastmediasorter.ui.share.SendToMenuManager

    @Inject lateinit var imageEditFactory: com.sza.fastmediasorter.ui.player.ImageEditFactory

    @Inject lateinit var standaloneHostFactory: StandaloneHostFactory

    @Inject lateinit var capabilityAvailability: CapabilityAvailability

    @Inject lateinit var mediaCapabilities: MediaCapabilities

    // S0410: draw overlay collaborators (shared with the in-app player).
    @Inject lateinit var drawKeepExportHelper: com.sza.fastmediasorter.ui.player.helpers.DrawKeepExportHelper

    // S0390: screen-rotation toggle for the Group A rotate button; capability hidden without a sensor.
    private val screenRotationManager = ScreenRotationManager()
    private val hasAccelerometer: Boolean by lazy { screenRotationManager.isAccelerometerPresent(this) }

    // S0410: created lazily on the first Draw tap; back-press only consults it if already created.
    private var drawSaveHelper: StandaloneDrawSaveHelper? = null

    private fun ensureDrawHelper(): StandaloneDrawSaveHelper =
        drawSaveHelper ?: StandaloneDrawSaveHelper(
            activity = this,
            imageContainer = binding.mediaContentArea,
            toolbarRoot = binding.drawOverlayToolbarStub.root,
            screenRotationManager = screenRotationManager,
            hasAccelerometer = hasAccelerometer,
            keepExportHelper = drawKeepExportHelper,
            mergeDrawOverlayUseCase = imageEditFactory.mergeDrawOverlay,
            lifecycleScope = lifecycleScope,
            getCurrentFile = { viewModel.state.value.mediaFile },
            getDisplayedBitmap = { binding.photoView.drawable?.toBitmap() },
            getImageDisplayRect = { binding.photoView.displayRect },
            setDisplayedBitmap = { binding.photoView.setImageBitmap(it) },
            onDelete = { fileOperations.deleteCurrentFile() },
            onDrawModeChanged = { drawing ->
                viewModel.setPagingHeld(drawing)
                setCommandActionsHiddenForDraw(drawing)
                setBottomPanelsHiddenForDraw(drawing)
            },
            // S0837: overwrite the launched screenshot on a default save, but only while the editor is
            // still on that file - a folder-paged neighbour must not be overwritten.
            getOverwriteTargetUri = {
                drawOverwriteSourceUri?.takeIf {
                    viewModel.state.value.mediaFile?.contentUri == it.toString()
                }
            },
            ioDispatcher = standaloneHostFactory.ioDispatcher,
        ).also { drawSaveHelper = it }

    /**
     * S0676: the draw editor mounts over the image, so the self-managed Copy/Move destination panels
     * must step aside while it is active (mirrors the in-app PlayerImmersiveModeManager). On enter the
     * current panel visibility is captured and both panels hidden; on exit it is restored verbatim, so a
     * read-only source that never showed the Move panel does not gain it back.
     */
    private fun setBottomPanelsHiddenForDraw(drawing: Boolean) {
        destinationPanelsSuppressed = drawing
        val copyPanel: View? = binding.bottomPanelsContainer.copyToPanel
        val movePanel: View? = binding.bottomPanelsContainer.moveToPanel
        if (drawing) {
            copyPanelVisibleBeforeDraw = copyPanel?.isVisible == true
            movePanelVisibleBeforeDraw = movePanel?.isVisible == true
            copyPanel?.isVisible = false
            movePanel?.isVisible = false
        } else {
            copyPanel?.isVisible = copyPanelVisibleBeforeDraw
            movePanel?.isVisible = movePanelVisibleBeforeDraw
        }
    }

    // Every top-panel action but Close would replace or rewrite the file under the strokes. Whole children
    // are switched, so a state update cannot re-show a button, and INVISIBLE keeps the panel height.
    private fun setCommandActionsHiddenForDraw(drawing: Boolean) {
        binding.topCommandPanel.children.filter { it.id != R.id.btnBack }.forEach { child ->
            child.isInvisible = drawing
            // btnBack's nextFocusRight can still hand focus to a button inside an invisible scroll view.
            (child as? ViewGroup)?.descendantFocusability =
                if (drawing) ViewGroup.FOCUS_BLOCK_DESCENDANTS else ViewGroup.FOCUS_AFTER_DESCENDANTS
        }
    }

    // S0676: remembers Copy/Move panel visibility across a draw session so exit restores the exact state.
    private var copyPanelVisibleBeforeDraw = false
    private var movePanelVisibleBeforeDraw = false

    // S0676/S0741: true while a fullscreen overlay suppresses the Copy/Move destination panels.
    // The populate coroutine can finish after the overlay has already hidden the panels; this gate
    // stops it from re-showing them until the overlay exits and restores the captured state.
    private var destinationPanelsSuppressed = false

    // S0393: Group A image editing reuses the shared seam-based PlayerCropDelegate (replaces the
    // standalone-only StandaloneImageEditController). The PlayerActionHost members below supply the
    // resolved editable file, overlay mount and in-place re-render hook.
    private val cropDelegate: PlayerCropDelegate by lazy {
        PlayerCropDelegate(
            host = this,
            imageCropManager = ImageCropManager(this, lifecycleScope, standaloneHostFactory.fileOperationUseCase),
        )
    }

    // The factory omits `binding` exactly as this host did: the trimmed layout never opens document viewers.
    private val viewManager: StandaloneViewManager by lazy {
        standaloneHostFactory.createViewManager(
            activity = this,
            root = binding.root,
            lifecycleScope = lifecycleScope,
        )
    }

    private var videoControlsManager: StandaloneVideoControlsManager? = null
    private var fullscreenManager: StandaloneFullscreenManager? = null

    // S1115: the fullscreen-exit overlay is added via <include> without an include-tag id, so it is not a
    // generated binding field (same reason PlayerBindingSafeViews resolves it by findViewById). Resolve
    // it lazily from the root once the layout is inflated.
    private val btnFullscreenExit: ImageButton by lazy {
        binding.root.findViewById(R.id.btnDocumentFullscreenExit)
    }

    // S0393 U1: Picture-in-Picture, ported from legacy StandalonePlayerActivity.
    private var pipManager: com.sza.fastmediasorter.ui.player.helpers.PictureInPictureManager? = null

    // Latest enablePictureInPicture value; null until the settings flow first emits.
    private var pipSettingEnabled: Boolean? = null

    // S2026: the immersive-fullscreen claim held when PiP started, re-asserted when PiP ends.
    private var wasFullscreenBeforePip = false

    // S2174: true only while onStop() actually released the video player, so onStart() rebuilds
    // exactly what was torn down. Mirrors VideoPlayerLifecycleHelper.wasLoadedBeforeStop.
    private var videoReleasedOnStop = false

    // S0393 wave-C: black-screen overlay (dim screen during video playback). Generic manager.
    private val blackScreenManagerDelegate = lazy {
        com.sza.fastmediasorter.ui.player.helpers.BlackScreenOverlayManager(
            java.lang.ref.WeakReference(this),
            com.sza.fastmediasorter.ui.player.helpers.SystemBarsManager(this),
            headingProviderLazy = dimHeadingProvider,
        )
    }
    private val blackScreenManager by blackScreenManagerDelegate

    // S0393 wave-C: TranslationManager only for its OCR recognition facade (extractTextOnly).
    private val ocrTranslationManagerDelegate = lazy {
        standaloneHostFactory.createTranslationManager(
            context = this,
            callback = object : com.sza.fastmediasorter.ui.player.helpers.TranslationManager.TranslationCallback {
                override fun showError(message: String) = runOnUiThread {
                    Toast.makeText(this@PhotoVideoStandaloneActivity, message, Toast.LENGTH_SHORT).show()
                }
                override fun showExtensionsRequiredError(message: String) = runOnUiThread {
                    com.sza.fastmediasorter.util.AppErrorNotifier.showWithAction(
                        activity = this@PhotoVideoStandaloneActivity,
                        message = message,
                        severity = com.sza.fastmediasorter.core.error.ErrorSeverity.CRITICAL,
                        actionLabel = getString(R.string.action_open),
                        onAction = {
                            startActivity(
                                com.sza.fastmediasorter.ui.settings.SettingsActivity.openExtensionsIntent(
                                    this@PhotoVideoStandaloneActivity
                                )
                            )
                        }
                    )
                }
                override fun showModelDownloadPrompt(
                    languageName: String,
                    onConfirm: () -> Unit,
                    onCancel: () -> Unit
                ) {
                    if (isFinishing || isDestroyed) {
                        onCancel()
                        return
                    }
                    com.google.android.material.dialog.MaterialAlertDialogBuilder(this@PhotoVideoStandaloneActivity)
                        .setTitle(R.string.download_translation_model_title)
                        .setMessage(getString(R.string.download_translation_model_message, languageName))
                        .setPositiveButton(R.string.ok) { _, _ -> onConfirm() }
                        .setNegativeButton(R.string.cancel) { _, _ -> onCancel() }
                        .setOnCancelListener { onCancel() }
                        .showBoundTo(this@PhotoVideoStandaloneActivity)
                }
            },
        )
    }
    private val ocrTranslationManager by ocrTranslationManagerDelegate

    // S0393 wave-C: OCR the displayed image and show extracted text in a scrollable, copyable dialog.
    private fun ocrCurrentImage() {
        if (!capabilityAvailability.isTranslationAvailable(this)) return
        val bitmap = binding.photoView.drawable?.toBitmap() ?: run {
            Toast.makeText(this, R.string.ocr_extract_image_failed, Toast.LENGTH_SHORT).show()
            return
        }
        lifecycleScope.launch {
            val settings = standaloneHostFactory.settingsRepository.getSettings().first()
            val sourceLang = com.sza.fastmediasorter.ui.player.helpers.TranslationManager
                .languageCodeToMLKit(settings.effectiveOcrLanguage())
            val text = withContext(Dispatchers.IO) { ocrTranslationManager.extractTextOnly(bitmap, sourceLang) }
            if (text != null && text.isNotBlank()) {
                com.sza.fastmediasorter.ui.dialog.ScrollableTextDialog.show(
                    this@PhotoVideoStandaloneActivity,
                    title = getString(R.string.camera_ocr_pane_original),
                    message = text,
                    monospace = true,
                )
            } else {
                Toast.makeText(this@PhotoVideoStandaloneActivity, R.string.ocr_no_text_found, Toast.LENGTH_SHORT).show()
            }
        }
    }

    // S0393 wave-C: OCR + translate the displayed image, show the translation in a dialog.
    private fun translateCurrentImage() {
        if (!capabilityAvailability.isTranslationAvailable(this)) return
        val bitmap = binding.photoView.drawable?.toBitmap() ?: run {
            Toast.makeText(this, R.string.ocr_extract_image_failed, Toast.LENGTH_SHORT).show()
            return
        }
        lifecycleScope.launch {
            val settings = standaloneHostFactory.settingsRepository.getSettings().first()
            val src = com.sza.fastmediasorter.ui.player.helpers.TranslationManager
                .languageCodeToMLKit(settings.translationSourceLanguage)
            val tgt = com.sza.fastmediasorter.ui.player.helpers.TranslationManager
                .languageCodeToMLKit(settings.translationTargetLanguage)
            val ocr = com.sza.fastmediasorter.ui.player.helpers.TranslationManager
                .languageCodeToMLKit(settings.effectiveOcrLanguage())
            val result = withContext(Dispatchers.IO) {
                ocrTranslationManager.recognizeAndTranslate(bitmap, src, tgt, ocr)
            }
            if (result != null) {
                com.sza.fastmediasorter.ui.dialog.ScrollableTextDialog.show(
                    this@PhotoVideoStandaloneActivity,
                    title = getString(R.string.translate),
                    message = result.second,
                    details = result.first,
                )
            } else {
                Toast.makeText(this@PhotoVideoStandaloneActivity, R.string.ocr_no_text_found, Toast.LENGTH_SHORT).show()
            }
        }
    }

    // S0610/S0919: Print receiver for the unified «Send to..» menu (S0459 ADR-10). Stages the displayed
    // bitmap to a private temp PNG and dispatches through PrintDispatchActivity so One UI reaches the
    // system print UI (BaseActivity's wrapped context otherwise trips "Can print only from an activity").
    // Returns false only when no rendered image is available, so the menu gate fails cleanly.
    override fun printMediaFile(mediaFile: MediaFile): Boolean {
        val bitmap = binding.photoView.drawable?.toBitmap() ?: return false
        lifecycleScope.launch {
            val staged = withContext(Dispatchers.IO) { stageBitmapForPrint(bitmap) }
            val dispatched = staged != null && PrintDispatchActivity.startImage(
                context = this@PhotoVideoStandaloneActivity,
                file = staged,
                jobLabel = mediaFile.name,
                displayName = mediaFile.name,
                chooserTitle = getString(R.string.print_share_chooser_title),
                fallbackMessage = getString(R.string.print_fallback_to_share),
                unavailableMessage = getString(R.string.error_print_unavailable),
            )
            if (!dispatched) {
                Toast.makeText(
                    this@PhotoVideoStandaloneActivity,
                    R.string.error_print_unavailable,
                    Toast.LENGTH_LONG
                ).show()
            }
        }
        return true
    }

    // Single-file staging dir cleared before each write - bounds temp usage to one PNG; cacheDir is
    // OS-reclaimable so no explicit lifecycle deletion is needed.
    private fun stageBitmapForPrint(bitmap: Bitmap): File? = runCatching {
        val dir = File(cacheDir, "print_tmp").apply {
            mkdirs()
            listFiles()?.forEach { it.delete() }
        }
        File(dir, "print_${System.nanoTime()}.png").also { target ->
            FileOutputStream(target).use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, PRINT_TEMP_PNG_QUALITY, out)
            }
        }
    }.getOrElse { error ->
        Timber.e(error, "PhotoVideoStandaloneActivity: failed to stage bitmap for print")
        null
    }

    private fun openClipTrimmerForCurrentVideo() {
        val file = viewModel.state.value.mediaFile ?: return
        viewManager.getExoPlayer()?.pause()
        val path = file.contentUri ?: file.path
        startActivity(
            com.sza.fastmediasorter.ui.trim.ClipTrimActivity.createIntent(
                context = this,
                source = com.sza.fastmediasorter.domain.model.ClipTrimSource(
                    sourcePath = path,
                    displayName = file.name,
                    mediaKind = com.sza.fastmediasorter.domain.model.ClipMediaKind.VIDEO,
                    fileSize = file.size,
                    isLiveStream = false,
                    resourceId = null,
                    canTrashOriginal = false,
                ),
            )
        )
    }

    // S0393 wave-C: capture the current video frame from the TextureView and save it to Pictures.
    private fun saveCurrentFrame() {
        val texture = findTextureView(binding.playerView) ?: run {
            Toast.makeText(this, R.string.error_unknown, Toast.LENGTH_SHORT).show()
            return
        }
        // Stays on the UI thread: TextureView.getBitmap() touches the view's layer (applyUpdate) and is not
        // documented thread-safe, so an IO-side copy would race the render thread. One user-initiated frame.
        val bitmap = runCatching { texture.bitmap }.getOrNull() ?: run {
            Toast.makeText(this, R.string.error_unknown, Toast.LENGTH_SHORT).show()
            return
        }
        lifecycleScope.launch(Dispatchers.IO) {
            // CAPTURE-OUTPUT: a video frame is `video_frame_<yyMMdd>_<HHmmss>.jpg` in Pictures/Frames.
            val name = CaptureFileNamer.shared.allocate(CaptureFileNamer.CaptureKind.VIDEO_FRAME, ".jpg")
            val values = android.content.ContentValues().apply {
                put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, name)
                put(android.provider.MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(android.provider.MediaStore.Images.Media.RELATIVE_PATH, FRAMES_RELATIVE_PATH)
            }
            val ok = runCatching {
                val uri = contentResolver.insert(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: return@runCatching false
                contentResolver.fillInsertedRow(uri) {
                    check(bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 95, it)) { "encode failed" }
                }
                true
            }.onFailure { Timber.e(it, "PhotoVideoStandaloneActivity: failed to save the video frame") }
                .getOrDefault(false)
            // S0470: when enabled, also place the extracted frame on the system clipboard. This host has
            // the live bitmap (no encoded temp file), so copy it as a lossless PNG via the shared role.
            val settings = standaloneHostFactory.settingsRepository.getSettings().first()
            val copiedToClipboard = if (settings.videoFrameCopyToClipboard) {
                imageClipboardWriter.copyBitmap(bitmap)
            } else {
                false
            }
            withContext(Dispatchers.Main) {
                Toast.makeText(
                    this@PhotoVideoStandaloneActivity,
                    if (ok) {
                        getString(R.string.save_frame_saved_to_resource, FRAMES_RELATIVE_PATH)
                    } else {
                        getString(R.string.error_unknown)
                    },
                    Toast.LENGTH_SHORT
                ).show()
                if (copiedToClipboard) {
                    Toast.makeText(
                        this@PhotoVideoStandaloneActivity,
                        R.string.video_frame_copied_to_clipboard,
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    private fun findTextureView(view: android.view.View?): android.view.TextureView? = when (view) {
        is android.view.TextureView -> view
        is android.view.ViewGroup -> (0 until view.childCount)
            .firstNotNullOfOrNull { findTextureView(view.getChildAt(it)) }
        else -> null
    }

    private var sleepTimerJob: kotlinx.coroutines.Job? = null

    // S0393 wave-C: sleep timer - pause playback after the chosen interval.
    private fun showSleepTimerDialog() {
        val minutes = intArrayOf(15, 30, 45, 60)
        val labels = minutes.map { "$it ${getString(R.string.minutes)}" }.toTypedArray()
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle(R.string.menu_sleep_timer)
            .setItems(labels) { _, which ->
                sleepTimerJob?.cancel()
                sleepTimerJob = lifecycleScope.launch {
                    kotlinx.coroutines.delay(minutes[which] * 60_000L)
                    viewManager.getExoPlayer()?.pause()
                    Toast.makeText(this@PhotoVideoStandaloneActivity, R.string.menu_sleep_timer, Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .showBoundTo(this@PhotoVideoStandaloneActivity)
    }
    private var trackSelectionManager: VideoTrackSelectionManager? = null
    private var videoTouchDelegate: StandaloneVideoTouchDelegate? = null

    // S0908: kept so onDestroy() can remove this exact instance before viewManager.release().
    private var tracksChangedListener: Player.Listener? = null
    private var playerSettingsManager: StandalonePlayerSettingsManager? = null
    private lateinit var keyboardHandler: PlayerKeyboardHandler

    private val pagingControls: StandalonePagingControlsBinder by lazy {
        StandalonePagingControlsBinder(
            viewModel = viewModel,
            btnPrev = binding.btnPagePrev,
            btnNext = binding.btnPageNext,
            btnRandom = binding.btnPageRandom,
            btnSlideshow = binding.btnPageSlideshow,
        )
    }

    /** Path of the file last handed to the viewManager; lets folder paging re-render on change. */
    private var lastShownPath: String? = null

    /** S0763: cached 3D/VR master-toggle state; updated by the settings collector in [observeData]. */
    private var cached3dVrEnabled = true

    /** One-shot guard so an [EXTRA_AUTO_ACTION] launch fires its action a single time. */
    private var autoActionConsumed = false

    /**
     * S0837: the launched source URI to overwrite on a default draw save. Non-null only for the
     * screenshot OPEN_IN_DRAW gesture ([EXTRA_DRAW_OVERWRITE_SOURCE]); null otherwise.
     */
    private var drawOverwriteSourceUri: Uri? = null

    /** Set by the crop-and-share auto-action; consumed on crop success, cleared on crop cancel. */
    private var pendingShareAfterCrop = false

    /** Backs the runtime [supportsFolderPaging] capability; updated from VM state. */
    private var folderPagingEnabled = false

    private val fileOperations: StandaloneFileOperationsHandler by lazy {
        standaloneHostFactory.createFileOperationsHandler(
            activity = this,
            root = binding.root,
            callbacks = StandaloneFileOpsCallbacks(
                getCurrentMediaFile = { viewModel.state.value.mediaFile },
                onRenameComplete = { newUri, newName -> viewModel.onRenameComplete(newUri, newName) },
                updateAudioMediaItem = { /* audio is a separate lane - never handled here */ },
                batchDeleteLauncher = batchDeleteLauncher,
                recoverableDeleteLauncher = recoverableDeleteLauncher,
                onPickCustomFolderForCopy = { file ->
                    customPathPicker.launch(com.sza.fastmediasorter.domain.model.FileOperationType.COPY, file)
                },
            ),
        )
    }

    // S0610: Copy/Move destination panels, reusing the shared in-app manager bound to this layout root.
    // No resource context: getCurrentResourceId returns -1 so the global destination list is shown intact.
    private val destinationButtonsManager: com.sza.fastmediasorter.ui.player.DestinationButtonsManager by lazy {
        standaloneHostFactory.createDestinationButtons(
            root = binding.root,
            lifecycleScope = lifecycleScope,
            callback = object : com.sza.fastmediasorter.ui.player.DestinationButtonsManager.DestinationButtonsCallback {
                override fun onCopyClicked(destination: MediaResource) = fileOperations.copyCurrentFileTo(destination)
                override fun onMoveClicked(destination: MediaResource) = fileOperations.moveCurrentFileTo(destination)
                override fun onCustomPathPickerRequested(
                    operationType: com.sza.fastmediasorter.domain.model.FileOperationType
                ) {
                    customPathPicker.launch(operationType, viewModel.state.value.mediaFile)
                }
                override fun getCurrentResourceId(): Long = -1L
                override fun getCurrentFilePath(): String? = viewModel.state.value.mediaFile?.path
                override fun onUpdateCommandAvailability() { /* panels are self-managed in standalone */ }
                override fun shouldShowDestinationPanels(): Boolean =
                    viewModel.state.value.mediaFile != null &&
                        !destinationPanelsSuppressed &&
                        pipManager?.isInPipMode != true &&
                        !(Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode)
            },
            shouldNumberSlots = { false },
            slotKeyGlyph = { null },
        )
    }

    // S0438: a player host keeps the screen on when either the global or the dependent player setting is on.
    override fun keepScreenAwakeFor(settings: AppSettings): Boolean =
        settings.preventSleep || settings.keepScreenOnPlayer

    override fun getViewBinding(): ActivityStandalonePhotoVideoBinding =
        ActivityStandalonePhotoVideoBinding.inflate(layoutInflater)

    // This activity owns its immersive insets handling - skip global edge-to-edge.
    override fun shouldEnableEdgeToEdge(): Boolean = false

    // Media playback fills the TV frame edge-to-edge.
    override val applyTvOverscanSafeArea: Boolean = false

    override fun getInitialFocusView(): View = binding.btnBack

    override fun setupViews() {
        setupWindowAndInsets()
        setupCloseButton()
        setupBackPressHandler()
        setupFileOperationButtons()
        pagingControls.setupClicks()
        setupKeyboardHandler()
        // The ViewModel outlives a recreated host, whose draw session is gone: nothing may stay held.
        viewModel.setPagingHeld(false)
        parseIncomingIntent()
    }

    private fun setupWindowAndInsets() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        // S0920: keep the OS status bar visible on the dark player chrome (see StandaloneSystemBars).
        com.sza.fastmediasorter.ui.player.helpers.StandaloneSystemBars.showStatusBarWithLightIcons(this)
        // Pad the command panel for status/caption bar (top) + nav bar (left/right in landscape)
        // so its buttons stay inside the system-bar safe area (Rule 18).
        ViewCompat.setOnApplyWindowInsetsListener(binding.topCommandPanel) { view, insets ->
            val statusBarTop = insets.getStatusBarHeightSafe(view.resources)
            val captionTop = insets.getInsets(WindowInsetsCompat.Type.captionBar()).top
            val cutoutTop = insets.getInsets(WindowInsetsCompat.Type.displayCutout()).top
            val topPadding = maxOf(statusBarTop, captionTop, cutoutTop)

            val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            val leftPadding = maxOf(nav.left, cutout.left)
            val rightPadding = maxOf(nav.right, cutout.right)

            view.setPadding(leftPadding, topPadding, rightPadding, view.paddingBottom)
            insets
        }
        // S0610: the Copy/Move panels container is the bottom-most child, so the nav-bar inset moves
        // here. When the panels are GONE the 0-height container still reserves the nav gap, keeping the
        // ExoPlayer button row above the nav bar; when visible, the destination grids clear it too.
        binding.bottomPanelsContainer.root.let { panels ->
            ViewCompat.setOnApplyWindowInsetsListener(panels) { view, insets ->
                val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
                view.setPadding(0, 0, 0, nav.bottom)
                insets
            }
        }
        // Captured before post: the runnable may run after onDestroy, where reading binding throws.
        val commandPanel = binding.topCommandPanel
        commandPanel.post { commandPanel.requestApplyInsets() }
        // S4305: this host keeps the status bar visible (S0920) and the media area runs under it once the
        // command panel is hidden, so the exit overlay needs the bar's height as extra top margin.
        btnFullscreenExit.applyTopSystemBarInsetMargin()
    }

    private fun setupCloseButton() {
        binding.btnBack.setImageResource(R.drawable.ic_clear)
        binding.btnBack.setOnClickListener { closeViewer() }
        binding.topCommandPanel.isVisible = true
        updateFullscreenExitButtonVisibility()
    }

    // The panel close and the exit key stay reachable in draw mode, so the editor takes them first and
    // asks about unsaved changes.
    private fun closeViewer() {
        if (drawSaveHelper?.handleBackPress() != true) finish()
    }

    // S1115: the overlay fullscreen-exit button is the only visible way back to the command panel while
    // a video plays fullscreen (panel hidden). Show it only for video with the panel hidden; images/gifs
    // and the commands-visible state keep it gone. Call after every command-panel visibility change.
    // S2026: never in PiP - the small window carries the system's own expand/close controls, and this
    // updater runs on every panel change, so without the gate it re-shows what the PiP manager hid.
    private fun updateFullscreenExitButtonVisibility() {
        val isVideoFullscreen = !binding.topCommandPanel.isVisible &&
            viewModel.state.value.mediaType == MediaType.VIDEO
        val isVideoControllerVisible = binding.playerView.isControllerFullyVisible
        val shouldBeVisible = isVideoFullscreen && isVideoControllerVisible && pipManager?.isInPipMode != true
        btnFullscreenExit.isVisible = shouldBeVisible
    }

    private fun setupBackPressHandler() {
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    // S0410: back cancels an active draw session before leaving the viewer.
                    if (drawSaveHelper?.handleBackPress() == true) return
                    if (isTaskRoot) {
                        val intent = Intent(
                            this@PhotoVideoStandaloneActivity,
                            com.sza.fastmediasorter.ui.main.MainActivity::class.java
                        ).apply {
                            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                        }
                        startActivity(intent)
                    }
                    finish()
                }
            }
        )
    }

    private fun setupFileOperationButtons() {
        // S0920: wire the Copy/Move panel headers so a header tap expands/collapses its grid.
        destinationButtonsManager.bindHeaderToggles()
        binding.btnDeleteCmd.isVisible = true
        binding.btnDeleteCmd.setOnClickListener { fileOperations.deleteCurrentFile() }
        binding.btnShareCmd.isVisible = true
        binding.btnShareCmd.setOnClickListener { fileOperations.shareCurrentFile() }
        binding.btnFavorite.isVisible = true
        binding.btnFavorite.setOnClickListener { viewModel.toggleFavorite() }
        binding.btnInfoCmd.isVisible = true
        binding.btnInfoCmd.setOnClickListener { showFileInfo() }
        // Rename stays hidden until the async capability check completes.
        binding.btnRenameCmd.isVisible = false
        binding.btnRenameCmd.setOnClickListener { fileOperations.showStandaloneRenameDialog() }
        // S0390: Group A bar buttons; visibility is driven from VM state in observeData.
        binding.btnEditCrop.setOnClickListener {
            cropDelegate.enterCropMode(ImageCropManager.CropMode.CROP)
        }
        binding.btnEditRotate.setOnClickListener { viewModel.toggleRotationSensor() }
        // S0393: the rotation toggle is a screen-orientation control (locks/unlocks the sensor),
        // independent of the file, so it is gated on the device sensor only - not on
        // editableImageFile, which would hide it for non-local content-URI images.
        binding.btnEditRotate.isVisible = hasAccelerometer
        // A narrow screen scrolls the row; the hidden commands must not show as half an icon.
        binding.topCommandScroll.showWholeButtonsOnly()
        binding.btnOverflowMenu.isVisible = true
        binding.btnOverflowMenu.setOnClickListener { anchor ->
            val popup = PopupMenu(this, anchor)
            popup.inflate(R.menu.overflow_menu_standalone_player)
            // S1407: icons off by default on PopupMenu - match the embedded player's rendering.
            popup.applyStandaloneOverflowIcons(anchor.context)
            // S0393: crop/compress/edit/Lens overwrite or share the source file, so they need a
            // resolved local writable image (editableImageFile). OCR/translate/print operate purely on
            // the displayed bitmap, so they only need a rendered image - gate those on the drawable,
            // which also restores them for non-local content-URI images (e.g. a share from another app),
            // matching the in-app player where they are gated on isImage, not on write access.
            val editable = viewModel.editableImageFile.value != null
            val hasBitmap = binding.photoView.drawable != null
            // S0410: crop-to-file / compress produce a NEW file, so they apply to any static image -
            // a non-local source is materialized to a cache file on tap (ensureEditableImage). Gate
            // them on the static-image type (mirrors the in-app isStaticBitmap); edit-in-place and
            // Lens still need a resolved local file (editableImageFile).
            val isStaticImage = viewModel.state.value.mediaType == MediaType.IMAGE
            popup.menu.findItem(R.id.menu_edit_crop_to_file).isVisible = isStaticImage
            popup.menu.findItem(R.id.menu_edit_compress).isVisible = isStaticImage
            popup.menu.findItem(R.id.menu_draw_overlay).isVisible = isStaticImage
            popup.menu.findItem(R.id.menu_edit_image).isVisible = editable
            // S0459 §11.7: the per-file Google Lens overflow item is dropped - the unified Send-to
            // menu (btnShareCmd -> SendToMenuManager) already offers the Lens receiver for image/gif.
            // The item stays in the shared menu (other hosts reference it), so hide it explicitly.
            popup.menu.findItem(R.id.menu_google_lens).isVisible = false
            popup.menu.findItem(R.id.menu_ocr_image).isVisible =
                hasBitmap && capabilityAvailability.isTranslationAvailable(this)
            popup.menu.findItem(R.id.menu_translate_image).isVisible =
                hasBitmap && capabilityAvailability.isTranslationAvailable(this)
            popup.menu.findItem(R.id.menu_image_text_settings).isVisible =
                hasBitmap && capabilityAvailability.isTranslationAvailable(this)
            // S0610: print is now a receiver of the unified «Send to..» menu (btnShareCmd), so the
            // isolated overflow print item is dropped for this host to keep a single invocation point.
            popup.menu.findItem(R.id.menu_print).isVisible = false
            val isVideo = viewModel.state.value.mediaType == MediaType.VIDEO
            popup.menu.findItem(R.id.menu_black_screen).isVisible = isVideo
            popup.menu.findItem(R.id.menu_save_frame).isVisible = isVideo
            popup.menu.findItem(R.id.menu_trim_clip).isVisible = isVideo && mediaCapabilities.supportsVideo
            popup.menu.findItem(R.id.menu_sleep_timer).isVisible = isVideo
            // S0995: manual visual rotation applies to every surface this host renders (image/gif/video).
            val rotatable = viewModel.state.value.mediaType.let {
                it == MediaType.IMAGE || it == MediaType.GIF || it == MediaType.VIDEO
            }
            popup.menu.findItem(R.id.menu_rotate_content_standalone).let { rotateItem ->
                rotateItem.isVisible = rotatable
                // S0995: a11y description distinct from the visible title (direction/magnitude).
                androidx.core.view.MenuItemCompat.setContentDescription(
                    rotateItem,
                    getString(R.string.rotate_content_90_desc)
                )
            }
            // S1364: the counter-clockwise twin follows the same rule as its forward partner.
            popup.menu.findItem(R.id.menu_rotate_content_ccw_standalone).let { rotateCcwItem ->
                rotateCcwItem.isVisible = rotatable
                androidx.core.view.MenuItemCompat.setContentDescription(
                    rotateCcwItem,
                    getString(R.string.rotate_content_ccw_desc)
                )
            }
            // S1364: parity items. Each mirrors the gate of the inline bar button that already
            // implements it, so the menu entry can never offer what the button would not.
            popup.menu.findItem(R.id.menu_edit_crop_standalone).isVisible = editable
            popup.menu.findItem(R.id.menu_rename_standalone).isVisible = binding.btnRenameCmd.isVisible
            popup.menu.findItem(R.id.menu_autorotate_standalone).let { autoRotateItem ->
                autoRotateItem.isVisible = hasAccelerometer
                autoRotateItem.isChecked = viewModel.rotationSensorEnabled.value
            }
            // S1364: hide the whole editing section when nothing inside it applies, because Android
            // does not remove an empty submenu - the same rule the embedded player follows.
            popup.menu.findItem(R.id.menu_edit_section_standalone).let { section ->
                val sub = section.subMenu
                section.isVisible = (0 until (sub?.size() ?: 0)).any { sub?.getItem(it)?.isVisible == true }
            }
            popup.menu.findItem(R.id.menu_stream_about).isVisible = false // audio stream mode only
            popup.menu.findItem(R.id.menu_youtube_music).isVisible = false // audio host only
            popup.menu.findItem(R.id.menu_lyrics).isVisible = false // audio host only
            popup.menu.findItem(R.id.menu_playback_speed).isVisible = false // audio host (video uses the control dialog)
            viewerCommands.populateMenu(popup.menu)
            popup.setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    R.id.menu_file_grid,
                    R.id.menu_file_list,
                    R.id.menu_file_number,
                    R.id.menu_frame_forward,
                    R.id.menu_frame_back,
                    R.id.menu_ab_loop -> viewerCommands.handleMenu(item.itemId)
                    R.id.menu_open_in_fms -> {
                        fileOperations.openInFms()
                        true
                    }
                    R.id.menu_edit_crop_to_file -> {
                        // S0410: materialize a non-local source to a cache file first, then crop.
                        lifecycleScope.launch {
                            viewModel.ensureEditableImage()
                            cropDelegate.enterCropMode(ImageCropManager.CropMode.CROP_TO_FILE)
                        }
                        true
                    }
                    R.id.menu_edit_compress -> {
                        lifecycleScope.launch {
                            viewModel.ensureEditableImage()
                            cropDelegate.startCompressedCopy()
                        }
                        true
                    }
                    R.id.menu_image_text_settings -> {
                        com.sza.fastmediasorter.ui.dialog.TranslationSettingsDialog.show(
                            context = this,
                            lifecycleOwner = this,
                            settingsRepository = standaloneHostFactory.settingsRepository,
                        )
                        true
                    }
                    R.id.menu_edit_image -> {
                        openImageEditDialog()
                        true
                    }
                    R.id.menu_draw_overlay -> {
                        ensureDrawHelper().enterDrawMode()
                        true
                    }
                    R.id.menu_ocr_image -> {
                        ocrCurrentImage()
                        true
                    }
                    R.id.menu_translate_image -> {
                        translateCurrentImage()
                        true
                    }
                    R.id.menu_save_frame -> {
                        saveCurrentFrame()
                        true
                    }
                    R.id.menu_trim_clip -> {
                        openClipTrimmerForCurrentVideo()
                        true
                    }
                    R.id.menu_sleep_timer -> {
                        showSleepTimerDialog()
                        true
                    }
                    R.id.menu_black_screen -> {
                        blackScreenManager.show()
                        true
                    }
                    R.id.menu_rotate_content_standalone -> {
                        viewModel.rotateSession90()
                        val newAngle = viewModel.state.value.sessionRotationAngle
                        photoVideoHandle.setContentRotationDegrees(newAngle)
                        true
                    }
                    R.id.menu_rotate_content_ccw_standalone -> {
                        viewModel.rotateSessionCounter90()
                        photoVideoHandle.setContentRotationDegrees(viewModel.state.value.sessionRotationAngle)
                        true
                    }
                    R.id.menu_edit_crop_standalone -> {
                        cropDelegate.enterCropMode(ImageCropManager.CropMode.CROP)
                        true
                    }
                    // The bar's Share button can be scrolled off a narrow screen; this entry is its stand-in.
                    R.id.menu_stream_share -> {
                        fileOperations.shareCurrentFile()
                        true
                    }
                    R.id.menu_rename_standalone -> {
                        fileOperations.showStandaloneRenameDialog()
                        true
                    }
                    R.id.menu_autorotate_standalone -> {
                        viewModel.toggleRotationSensor()
                        true
                    }
                    else -> false
                }
            }
            popup.show()
        }
    }

    // S0393: unified onto the shared StandaloneKeyboardManager (was PhotoVideoStandaloneKeyboardManager).
    private val viewerCommands by lazy {
        com.sza.fastmediasorter.ui.player.standalone.helpers.StandaloneViewerCommandManager(
            host = this,
            viewModel = viewModel,
            getPlayer = { viewManager.getPlayer(viewModel.state.value.mediaType) },
            applyRotation = { viewManager.setContentRotationDegrees(it) },

        )
    }

    // Built on the first zoom key, when the binding and the photo view exist.
    private val stillZoom: StillImageZoomManager by lazy {
        StillImageZoomManager(binding.photoView) {
            val file = viewModel.state.value.mediaFile
            if (file?.width != null && file.height != null) file.width to file.height else null
        }
    }

    private fun setupKeyboardHandler() {
        keyboardHandler = StandaloneKeyboardManager(
            keyBindingManager = keyBindingManager,
            getActivePlayer = { viewManager.getExoPlayer() },
            getCurrentMediaType = { viewModel.state.value.mediaFile?.type },
            onDelete = { fileOperations.deleteCurrentFile() },
            onExit = { closeViewer() },
            onShowRename = { fileOperations.showStandaloneRenameDialog() },
            onShowInfo = { showFileInfo() },
            onToggleCommandPanel = {
                binding.topCommandPanel.isVisible = !binding.topCommandPanel.isVisible
                updateFullscreenExitButtonVisibility()
            },
            onToggleFullscreen = { fullscreenManager?.toggleFullscreen() },
            onToggleFavourite = { viewModel.toggleFavorite() },
            onNextFile = { viewModel.pageNext() },
            onPreviousFile = { viewModel.pagePrevious() },
            onToggleSlideshow = { viewModel.toggleSlideshow() },
            onShowContextMenu = {
                binding.topCommandPanel.isVisible = !binding.topCommandPanel.isVisible
                updateFullscreenExitButtonVisibility()
            },
            onToggleRotationSensor = { viewModel.toggleRotationSensor() },
            onShowHelp = { com.sza.fastmediasorter.ui.player.helpers.PlayerHelpEntryManager.open(this) },
        ).also {
            it.viewerCommands = viewerCommands
            it.stillZoom = { stillZoom }
            it.isDrawEditorOpen = { drawSaveHelper?.isDrawModeActive == true }
            it.onDrawRefused = drawEditorRefusalHint(this)
        }.handler.also { it.textInputFocused = { currentFocus?.onCheckIsTextEditor() == true } }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (::keyboardHandler.isInitialized &&
            keyboardHandler.handleKeyDown(keyCode, event)
        ) {
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (::keyboardHandler.isInitialized &&
            keyboardHandler.handlePointerEvent(window.decorView, event)
        ) {
            return true
        }
        return super.dispatchGenericMotionEvent(event)
    }

    // Standalone player surface routes motion through its own keyboard/pointer handler; the shared
    // gamepad navigation layer must not also move focus here. S0508.
    override fun shouldHandleGamepadNavigation(): Boolean = false

    private fun showFileInfo() {
        val file = viewModel.state.value.mediaFile ?: return
        if (isFinishing || isDestroyed) return
        // The factory leaves the three audio/download parameters at their null defaults, which is
        // what this host passed explicitly - it has no audio lane and no network download path.
        standaloneHostFactory.createFileInfoDialog(context = this, mediaFile = file).show()
    }

    /** Runs the one-shot [EXTRA_AUTO_ACTION] requested at launch (draw / translate), once, for images only. */
    private fun maybeRunAutoAction(type: MediaType) {
        if (autoActionConsumed || type != MediaType.IMAGE) return
        when (intent?.getStringExtra(EXTRA_AUTO_ACTION)) {
            AUTO_ACTION_DRAW -> {
                autoActionConsumed = true
                ensureDrawHelper().enterDrawMode()
            }
            AUTO_ACTION_SEND_TO -> {
                autoActionConsumed = true
                fileOperations.shareCurrentFile()
            }
            AUTO_ACTION_CROP_AND_SHARE -> {
                autoActionConsumed = true
                launchCropAndShareAutoAction()
            }
        }
    }

    private fun launchCropAndShareAutoAction() {
        lifecycleScope.launch {
            viewModel.ensureEditableImage()
            if (viewModel.editableImageFile.value == null) {
                pendingShareAfterCrop = false
                return@launch
            }
            pendingShareAfterCrop = true
            cropDelegate.enterCropMode(ImageCropManager.CropMode.CROP)
        }
    }

    private fun parseIncomingIntent() {
        val uri = when (intent?.action) {
            Intent.ACTION_VIEW -> intent.data
            Intent.ACTION_SEND -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
            }
            else -> intent?.data
        }
        if (uri == null) {
            Toast.makeText(this, R.string.error_opening_file_simple, Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        if (DefaultPlayerProbe.isProbe(uri)) {
            Timber.d("PhotoVideoStandalone: ignoring default-player probe URI, finishing")
            finish()
            return
        }
        // S0837: remember the screenshot source so a default draw save overwrites it in place.
        if (intent?.getBooleanExtra(EXTRA_DRAW_OVERWRITE_SOURCE, false) == true) {
            drawOverwriteSourceUri = uri
        }
        // Folder paging enumerates only image/gif/video neighbours - the types this host renders.
        viewModel.setHostSupportedTypes(setOf(MediaType.IMAGE, MediaType.GIF, MediaType.VIDEO))
        viewModel.loadFromIncomingUri(uri, intent?.type)
    }

    override fun observeData() {
        collectOnLifecycle(viewModel.state) { state ->
            binding.progressBar.isVisible = state.isLoading
            if (state.isLoading) return@collectOnLifecycle
            state.errorMessage?.let { error ->
                Toast.makeText(this@PhotoVideoStandaloneActivity, error, Toast.LENGTH_SHORT).show()
                finish()
                return@collectOnLifecycle
            }
            val file = state.mediaFile ?: return@collectOnLifecycle
            val type = state.mediaType ?: return@collectOnLifecycle
            if (type != MediaType.IMAGE && type != MediaType.GIF && type != MediaType.VIDEO) {
                // Audio + documents + binaries are other lanes - reject here, mirroring TextStandalone.
                Toast.makeText(
                    this@PhotoVideoStandaloneActivity,
                    R.string.unsupported_format_use_external_player,
                    Toast.LENGTH_SHORT
                ).show()
                finish()
                return@collectOnLifecycle
            }
            if (file.path != lastShownPath) {
                val onVideoReady: ((PlayerView) -> Unit)? =
                    if (type == MediaType.VIDEO) ({ pv -> setupVideoControls(pv) }) else null
                // S1041: defer the launch auto-action (OCR/translate) until the image drawable is
                // decoded - firing it synchronously after show() raced the async Glide load and read a
                // null bitmap, spuriously toasting ocr_extract_image_failed on the gesture-screenshot flow.
                val onImageReady: (() -> Unit)? =
                    if (type == MediaType.IMAGE) ({ maybeRunAutoAction(type) }) else null
                viewManager.show(file, type, onVideoReady, onImageReady)
                lastShownPath = file.path
                // S0610: build the Copy/Move destination grids for the shown file (runs in a coroutine
                // inside the manager, so it does not delay first render).
                destinationButtonsManager.populateDestinationButtons()
            }
            folderPagingEnabled = state.supportsFolderPaging
            pagingControls.applyState(state.supportsFolderPaging, state.isSlideshowActive)
            updateRenameButtonVisibility()
        }
        collectOnLifecycle(viewModel.isFavorite) { isFav ->
            binding.btnFavorite.setImageResource(
                if (isFav) R.drawable.ic_star_filled else R.drawable.ic_star_outline
            )
            binding.btnFavorite.contentDescription = getString(
                if (isFav) R.string.cd_remove_from_favorites else R.string.cd_add_to_favorites
            )
        }
        collectOnLifecycle(viewModel.messageFlow) { message ->
            Toast.makeText(this@PhotoVideoStandaloneActivity, message, Toast.LENGTH_SHORT).show()
        }
        // S0390: gate Group A image actions on the editable-image state × the type-specific capability.
        collectOnLifecycle(viewModel.editableImageFile) { editFile ->
            // Crop overwrites the source in place, so it needs a writable local image. The rotation
            // toggle is decoupled (set once in setupFileOperationButtons) - it needs no file.
            binding.btnEditCrop.isVisible = editFile != null && supportsTypeSpecificActions && !isTvDevice()
        }
        collectOnLifecycle(viewModel.rotationSensorEnabled) { enabled ->
            if (hasAccelerometer) {
                screenRotationManager.apply(
                    activity = this@PhotoVideoStandaloneActivity,
                    followSystem = false,
                    sensorEnabled = enabled,
                    hasAccelerometer = true,
                )
            }
            binding.btnEditRotate.setImageResource(
                if (enabled) R.drawable.ic_screen_rotation else R.drawable.ic_rotation_locked
            )
            binding.btnEditRotate.contentDescription = getString(
                if (enabled) {
                    R.string.rotation_toggle_sensor_on_desc
                } else {
                    R.string.rotation_toggle_sensor_off_desc
                }
            )
        }
        // S0763: keep the 3D/VR master-toggle snapshot current for the playback control dialog.
        // The PiP button follows the same flow here, collected once from onCreate: setupPictureInPicture()
        // is reached from onStart() through the video rebuild, where a collector would repeat per start.
        collectOnLifecycle(standaloneHostFactory.settingsRepository.getSettings()) { settings ->
            cached3dVrEnabled = !settings.disable3dVr
            pipSettingEnabled = settings.enablePictureInPicture
            pipManager?.setupPipButton(settings.enablePictureInPicture, isAudio = false)
        }
    }

    private fun updateRenameButtonVisibility() = fileOperations.updateRenameButtonVisibility()

    // ── Video controls (mirrors StandalonePlayerActivity's VIDEO subset) ──────────

    // S0393 wave-C: full image edit (rotate/flip/filters/adjust) via the generic ImageEditDialog;
    // onEditComplete re-decodes the in-place-edited file through the existing seam reload path.
    private fun openImageEditDialog() {
        val file = viewModel.editableImageFile.value ?: return
        if (isFinishing || isDestroyed) return
        val dialog = ImageEditDialog(
            context = this,
            imagePath = file.path,
            applyImageEditPlanUseCase = imageEditFactory.applyImageEditPlan,
            networkImageEditUseCase = imageEditFactory.networkImageEdit,
            onEditComplete = { viewModel.state.value.mediaFile?.let { viewManager.reloadImage(it) } },
            onCopySaved = ::onFileSavedInFolder,
            writeConsentManager = imageWriteConsentManager,
        )
        activeImageEditDialog = dialog
        dialog.setOnDismissListener {
            if (activeImageEditDialog === dialog) activeImageEditDialog = null
        }
        dialog.show()
    }

    // S0393 U2: per-file playback-control dialog (speed / track / subtitles / hue / brightness),
    // ported from legacy StandalonePlayerActivity.showPlaybackControlDialog.
    private fun showPlaybackControlDialog() {
        if (isFinishing || isDestroyed) return
        val type = viewModel.state.value.mediaType
        if (type != MediaType.VIDEO && type != MediaType.AUDIO) return
        val fm = supportFragmentManager
        if (fm.isStateSaved) return
        if (fm.findFragmentByTag(PlaybackControlDialogFragment.TAG) != null) return
        PlaybackControlDialogFragment().show(fm, PlaybackControlDialogFragment.TAG)
    }

    // S0393 U1: wire Picture-in-Picture once a video PlayerView is ready (mirrors legacy host).
    private fun setupPictureInPicture(pv: PlayerView) {
        if (pipManager != null) return
        val manager = com.sza.fastmediasorter.ui.player.helpers.PictureInPictureManager(
            activity = this,
            playerView = pv,
            // S2026: btnFullscreenExit joins the panel - see updateFullscreenExitButtonVisibility.
            chromeToHide = listOfNotNull(
                binding.topCommandPanel,
                btnFullscreenExit,
                binding.bottomPanelsContainer.copyToPanel,
                binding.bottomPanelsContainer.moveToPanel,
            ),
            getPlayer = { viewManager.getExoPlayer() },
            onPlay = { viewManager.getExoPlayer()?.play() },
            onPause = { viewManager.getExoPlayer()?.pause() },
            isVideoPlaying = { viewManager.getExoPlayer()?.isPlaying == true },
        )
        pipManager = manager
        pipSettingEnabled?.let { manager.setupPipButton(it, isAudio = false) }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        pipManager?.onUserLeaveHint(pipManager?.isEnabled ?: false)
    }

    // Single-arg override kept for legacy minSdk 23: on API 24-25 the framework calls only this
    // signature (two-arg added in API 26), so migrating away would drop PiP handling on those devices.
    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode)
        // S2026: PiP takes the window out of immersive fullscreen, so the fullscreen claim stops being
        // true the moment PiP starts. Dropping it here is what stops the "system bars are back" inset
        // dispatch that arrives after the PiP exit from reading as a user swipe and restoring the
        // command panel - the state the pre-PiP window never had. Re-asserting fullscreen afterwards
        // both restores the immersive window the user left and re-arms the manager's own guard.
        val fsManager = fullscreenManager
        if (isInPictureInPictureMode) {
            wasFullscreenBeforePip = fsManager?.isFullscreenActive == true
            fsManager?.releaseFullscreenClaim()
        }
        pipManager?.onPictureInPictureModeChanged(isInPictureInPictureMode)
        if (!isInPictureInPictureMode) {
            if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                // Closing PiP with its X button can dispatch onStop while isInPictureInPictureMode is still true.
                if (!videoReleasedOnStop) {
                    videoReleasedOnStop = true
                    viewManager.onStopVideo()
                }
                wasFullscreenBeforePip = false
                return
            }
            if (wasFullscreenBeforePip && fsManager != null) {
                fsManager.enterFullscreenWithPanel(binding.topCommandPanel) {
                    updateFullscreenExitButtonVisibility()
                }
            }
            wasFullscreenBeforePip = false
        }
        updateFullscreenExitButtonVisibility()
    }

    // S0393: reapply window insets after rotation (configChanges handles orientation here, so the
    // activity is not recreated) - ported from legacy host to keep the panel clear of system bars.
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        // Captured before post: the runnable may run after onDestroy, where reading binding throws.
        val commandPanel = binding.topCommandPanel
        commandPanel.post { commandPanel.requestApplyInsets() }
        if (blackScreenManagerDelegate.isInitialized()) {
            blackScreenManager.onHostConfigurationChanged()
        }
    }

    private fun setupVideoControls(pv: PlayerView) {
        videoControlsManager?.release()
        videoTouchDelegate?.release()
        val controlsManager = StandaloneVideoControlsManager(
            playerView = pv,
            commandPanel = binding.topCommandPanel,
            callback = object : StandaloneVideoControlsManager.StandaloneVideoControlsCallback {
                // S0393 U2: ported from legacy StandalonePlayerActivity - the dialog reads this host
                // via PlayerHostCapabilities + videoPlayerHandle (both already implemented).
                override fun showPlaybackControlDialog() = this@PhotoVideoStandaloneActivity.showPlaybackControlDialog()

                // S1114: standalone VR entry from the transport row (host has no VR badge of its own).
                override fun onVrLaunchClicked() {
                    viewModel.state.value.mediaFile?.let { vrCinemaLaunchManager.launch(it) }
                }
                override fun isVrEntryAvailable(): Boolean =
                    vrCinemaLaunchManager.isAvailable &&
                        viewModel.state.value.mediaType == MediaType.VIDEO
                override fun onControllerVisibilityChanged(visibility: Int) {
                    updateFullscreenExitButtonVisibility()
                }
            }
        )
        controlsManager.setupVideoControls()
        videoControlsManager = controlsManager
        setupPictureInPicture(pv)

        val fsManager = StandaloneFullscreenManager(this)
        fullscreenManager = fsManager
        // S1115: the overlay exit button restores the command panel (leaves fullscreen) - the same path
        // as the edge-swipe callback below, but visible and discoverable.
        btnFullscreenExit.setOnClickListener {
            UserActionLogger.logButtonClick("FullscreenExit", "PhotoVideoStandaloneActivity")
            fsManager.exitFullscreenWithPanel(binding.topCommandPanel) {
                updateFullscreenExitButtonVisibility()
            }
        }
        // S0920: honor "open video in fullscreen" instead of always hiding the system bars.
        // When on, enter true fullscreen - system bars AND the command panel hidden together, so the
        // panel stays the single source of truth for "in fullscreen"; when off, keep both visible
        // (commands mode). An edge-swipe restores the panel via setupTransientBarsExitCallback below.
        lifecycleScope.launch {
            val openFullscreen = standaloneHostFactory.settingsRepository.getSettings().first().openVideoInFullscreen
            if (openFullscreen) {
                fsManager.enterFullscreenWithPanel(binding.topCommandPanel) {
                    updateFullscreenExitButtonVisibility()
                }
            }
        }
        // S1202: take the same path as btnFullscreenExit above, so the swipe leaves fullscreen instead
        // of restoring the panel while the window stays immersive and the manager still reads active.
        fsManager.setupTransientBarsExitCallback {
            if (!binding.topCommandPanel.isVisible) {
                fsManager.exitFullscreenWithPanel(binding.topCommandPanel) {
                    updateFullscreenExitButtonVisibility()
                }
            }
        }

        val trackManager = VideoTrackSelectionManager(
            getPlayer = { viewManager.getExoPlayer() },
            getPlayerView = { pv },
            labelContext = { this }
        )
        trackSelectionManager = trackManager

        playerSettingsManager = standaloneHostFactory.createSettingsManager(
            activity = this,
            playerView = pv,
            trackSelectionManager = trackManager,
            lifecycleScope = lifecycleScope,
        )

        val tracksListener = object : Player.Listener {
            override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
                controlsManager.updateTrackButtonsVisibility(
                    hasMultipleAudio = trackManager.hasMultipleAudioTracks(),
                    hasSubtitles = trackManager.hasSubtitleTracks()
                )
            }
        }
        tracksChangedListener = tracksListener
        viewManager.getExoPlayer()?.addListener(tracksListener)

        val touchDelegate = StandaloneVideoTouchDelegate(
            activity = this,
            playerView = pv,
            rootView = binding.root,
            getBrightnessProgress = { viewManager.getBrightnessProgress() },
            setBrightnessProgress = { progress -> viewManager.setBrightnessProgress(progress) },
            getBrightnessPercentOffset = { viewManager.getBrightnessPercentOffset() }
        )
        touchDelegate.attachIndicator(binding.tvVideoGestureIndicator)
        videoTouchDelegate = touchDelegate

        @SuppressLint("ClickableViewAccessibility")
        val touchListener = View.OnTouchListener { _, event ->
            val consumed = touchDelegate.handleTouchEvent(event)
            if (!consumed && event.actionMasked == MotionEvent.ACTION_UP) pv.performClick()
            consumed
        }
        pv.setOnTouchListener(touchListener)
        Timber.d("PhotoVideoStandalone: video controls setup complete")
    }

    // ── Lifecycle ─────────────────────────────────────────────────────────────

    override fun onResumeWithViews() {
        viewManager.onResume()
    }

    override fun onPause() {
        // S0393 U1: keep playback running when the activity pauses to enter PiP.
        val isInPip = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode
        if (!isInPip) viewManager.onPause()
        super.onPause()
    }

    // S0893: API24+ multi-window release edge - release the video codec while backgrounded.
    override fun onStop() {
        super.onStop()
        // S2174: releaseVideoPlayer() calls clearVideoSurface() before release(), so running it while
        // the window is still on screen in PiP strips the output surface and the floating window goes
        // black for the rest of its life - onStart() never fires again to rebuild it. S0893's contract
        // is a backgrounded host, and a PiP window is neither backgrounded nor invisible; teardown of a
        // PiP session lands in onDestroy() instead. Guard mirrors onPause() above.
        val isInPip = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode
        val release = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && !isInPip
        videoReleasedOnStop = release
        if (release) viewManager.onStopVideo()
    }

    // S0893: rebuild only the video path - audio/image/document types have nothing to recreate here.
    override fun onStart() {
        super.onStart()
        // S2174: rebuild only what onStop() actually tore down. An unconditional show() re-created the
        // player under an already-visible PiP window whenever the OS dispatched a stop/start pair
        // across the PiP transition, losing the frame on the rebuild.
        if (!videoReleasedOnStop) return
        videoReleasedOnStop = false
        if (viewModel.state.value.mediaType == MediaType.VIDEO) {
            viewModel.state.value.mediaFile?.let { file ->
                viewManager.show(file, MediaType.VIDEO, onVideoReady = { pv -> setupVideoControls(pv) })
            }
        }
    }

    override fun onDestroy() {
        fullscreenManager?.exitFullscreen()
        fullscreenManager = null
        videoControlsManager?.release()
        videoControlsManager = null
        trackSelectionManager = null
        videoTouchDelegate?.release()
        videoTouchDelegate = null
        playerSettingsManager = null
        pipManager?.release()
        pipManager = null
        viewManager.getExoPlayer()?.let { player -> tracksChangedListener?.let(player::removeListener) }
        tracksChangedListener = null
        viewManager.release()
        // Only release when OCR actually ran - touching the delegate would build ML Kit backends here.
        if (ocrTranslationManagerDelegate.isInitialized()) ocrTranslationManager.release()
        super.onDestroy()
    }

    // ── PlayerActionHost (S0393) ──────────────────────────────────────────────
    // Single external file, no resource context. actionCurrentFile is the URI resolved to a writable
    // local image path (editableImageFile), which crop needs to overwrite in place / save a copy.

    override val hostActivity: AppCompatActivity get() = this
    override val hostScope: LifecycleCoroutineScope get() = lifecycleScope
    override val actionCurrentFile: MediaFile? get() = viewModel.editableImageFile.value
    override val actionCurrentResource: MediaResource? get() = null
    override val overlayMountTarget: ViewGroup get() = binding.mediaContentArea
    override val imagePinchTarget: View get() = binding.photoView

    // Null when photoView has no drawable; an empty rect makes the crop delegate fall back to the
    // legacy full-view mapping instead of dividing by a zero-size rect.
    override fun imageDisplayRect(): RectF = binding.photoView.displayRect ?: RectF()

    // S0410: the draw overlay merges its strokes onto this base bitmap.
    override val displayedBitmap: Bitmap? get() = binding.photoView.drawable?.toBitmap()

    override fun reloadCurrentImageInPlace() {
        viewModel.state.value.mediaFile?.let { viewManager.reloadImage(it) }
        if (pendingShareAfterCrop) {
            // Crop success path: share the cropped local copy, not the original (possibly content://) file.
            pendingShareAfterCrop = false
            viewModel.editableImageFile.value?.let { fileOperations.shareLocalCopy(it) }
        }
    }

    override fun onCropFlowCancelled() {
        pendingShareAfterCrop = false
    }

    override fun isPendingShareAfterCrop(): Boolean = pendingShareAfterCrop

    override fun restorePendingShareAfterCrop(pending: Boolean) {
        pendingShareAfterCrop = pending
    }

    override fun onFileSavedInFolder(savedPath: String) {
        val fileName = savedPath.substringAfterLast('/')
        Toast.makeText(this, savedCopyText(savedPath), Toast.LENGTH_LONG).show()
        if (pendingShareAfterCrop) {
            // The source could not be overwritten, so the crop to share is the new file.
            pendingShareAfterCrop = false
            viewModel.editableImageFile.value
                ?.let { fileOperations.shareLocalCopy(it.copy(path = savedPath, name = fileName)) }
        }
    }

    // ── PlayerHostCapabilities ──────────────────────────────────────────────────

    override val supportsListNavigation: Boolean = false

    // Slideshow auto-advance runs over the enumerated folder list, so it tracks folder paging.
    override val supportsSlideshow: Boolean get() = folderPagingEnabled
    override val supportsPersistentAudio: Boolean = false
    override val supportsCast: Boolean = false
    override val supportsCommandPanelFolding: Boolean = false
    override val supportsFolderPaging: Boolean get() = folderPagingEnabled

    override val currentMediaFile: StateFlow<MediaFile?> by lazy {
        viewModel.state.map { it.mediaFile }
            .stateIn(lifecycleScope, SharingStarted.Eagerly, viewModel.state.value.mediaFile)
    }

    override val currentMediaType: StateFlow<MediaType?> by lazy {
        viewModel.state.map { it.mediaType }
            .stateIn(lifecycleScope, SharingStarted.Eagerly, viewModel.state.value.mediaType)
    }

    override val stereoMode: StateFlow<StereoMode> get() = viewModel.stereoMode
    override val detectedStereoMode: StateFlow<StereoMode> get() = viewModel.detectedStereoMode

    // S0763: gate the dialog's "3D" section on the cached 3D/VR master-toggle state.
    override val is3dVrEnabled: Boolean get() = cached3dVrEnabled

    override fun setStereoMode(mode: StereoMode) = viewModel.setStereoMode(mode)
    override fun rememberStereoModeForCurrentFile(mode: StereoMode) =
        viewModel.rememberStereoModeForCurrentFile(mode)

    override val videoPlayerHandle: VideoPlayerHandle get() = photoVideoHandle

    private val photoVideoHandle: VideoPlayerHandle by lazy {
        PhotoVideoStandaloneVideoHandle(
            viewManager = viewManager,
            trackSelectionManager = { trackSelectionManager },
            currentMediaType = { viewModel.state.value.mediaType },
        )
    }

    override val isAudioServiceActive: Boolean = false

    // S2907: player volume for the playback-control dialog.
    override fun getPlayerVolume(): Float = viewManager.getExoPlayer()?.volume ?: 1f

    override fun setPlayerVolume(volume: Float) {
        viewManager.getExoPlayer()?.volume = volume
    }

    override fun showMessage(message: String) = viewModel.showMessage(message)

    override fun requestFinishAfterDelete() = finish()

    companion object {
        /** Names a one-shot action to run after the image is shown (set by the screenshot gesture dispatcher). */
        const val EXTRA_AUTO_ACTION = "auto_action"
        const val AUTO_ACTION_DRAW = "draw"
        const val AUTO_ACTION_SEND_TO = "send_to"
        const val AUTO_ACTION_CROP_AND_SHARE = "crop_and_share"

        /**
         * S0837: set by the screenshot OPEN_IN_DRAW gesture. When true, a default save inside the draw
         * editor overwrites the launched source URI in place instead of writing a new file; an explicit
         * "Save as.." still creates a new file. Never set for photo-edit or the manual draw menu.
         */
        const val EXTRA_DRAW_OVERWRITE_SOURCE = "draw_overwrite_source"
    }
}
