package com.sza.fastmediasorter.ui.player.standalone

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.PopupMenu
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.capability.CapabilityAvailability
import com.sza.fastmediasorter.core.capability.MediaCapabilities
import com.sza.fastmediasorter.core.share.SharePrintHost
import com.sza.fastmediasorter.core.ui.BaseActivity
import com.sza.fastmediasorter.databinding.ActivityStandaloneTextBinding
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.ui.player.DefaultPlayerProbe
import com.sza.fastmediasorter.ui.player.StandalonePlayerViewModel
import com.sza.fastmediasorter.ui.player.buildEncodingPickerDialogBuilder
import com.sza.fastmediasorter.ui.player.helpers.DocumentPrintHost
import com.sza.fastmediasorter.ui.player.helpers.DocumentPrintManager
import com.sza.fastmediasorter.ui.player.helpers.NetworkFileManager
import com.sza.fastmediasorter.ui.player.helpers.PlayerBindingSafeViews
import com.sza.fastmediasorter.ui.player.helpers.SearchControlsManager
import com.sza.fastmediasorter.ui.player.helpers.StandaloneFileOperationsHandler
import com.sza.fastmediasorter.ui.player.helpers.TextViewerManager
import com.sza.fastmediasorter.ui.player.helpers.TranslationManager
import com.sza.fastmediasorter.util.showBoundTo
import com.sza.fastmediasorter.utils.collectOnLifecycle
import com.sza.fastmediasorter.utils.getStatusBarHeightSafe
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject

/**
 * S0380: specialized standalone activity for plain-text files opened from external intents.
 * Inflates a trimmed layout (no media/pdf/epub/audio view hierarchies) and drives only
 * [TextViewerManager], so the heavy media SDKs (ExoPlayer/Glide/PDF/WebView) are never class-loaded
 * for a text open. File operations / favourite reuse the shared standalone helpers + ViewModel.
 */
@SuppressLint("UnsafeIntentLaunch")
@AndroidEntryPoint
class TextStandaloneActivity : BaseActivity<ActivityStandaloneTextBinding>(), SharePrintHost, DocumentPrintHost {

    private val viewModel: StandalonePlayerViewModel by viewModels()

    private val batchDeleteLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result -> fileOperations.handleBatchDeleteResult(result.resultCode == RESULT_OK) }

    private val recoverableDeleteLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result -> fileOperations.handleRecoverableDeleteResult(result.resultCode == RESULT_OK) }

    // S0612: custom-path («..») destination for Copy/Move. The manager keeps the pending operation in
    // saved state, so a tree picked after process death is still copied or moved into.
    private val customPathPicker =
        StandaloneCustomPathPickManager(this, { viewModel.state }) { op, source, treeUri, label ->
            val isMove = op == com.sza.fastmediasorter.domain.model.FileOperationType.MOVE
            fileOperations.transferToPath(source, treeUri, label, isMove)
        }

    // S1329: the repositories, use cases and network collaborators this host used to field-inject now live
    // behind the factory, which builds each manager itself (Rule 3).
    @Inject lateinit var standaloneHostFactory: StandaloneHostFactory

    @Inject lateinit var keyBindingManager: com.sza.fastmediasorter.core.input.KeyBindingManager

    @Inject lateinit var capabilityAvailability: CapabilityAvailability

    @Inject lateinit var mediaCapabilities: MediaCapabilities

    // S0393 wave-C: enables in-place text editing (save) for writable local text files.
    private val textEditorSaveFlow by lazy {
        standaloneHostFactory.createTextEditorSaveFlow(context = this, scope = lifecycleScope)
    }

    // S0393 U4/U5: keyboard / D-pad handler (text-scroll + paging).
    private lateinit var keyboardHandler: com.sza.fastmediasorter.ui.player.helpers.PlayerKeyboardHandler

    private val fileOperations: StandaloneFileOperationsHandler by lazy {
        standaloneHostFactory.createFileOperationsHandler(
            activity = this,
            root = binding.root,
            callbacks = StandaloneFileOpsCallbacks(
                getCurrentMediaFile = { viewModel.state.value.mediaFile },
                onRenameComplete = { newUri, newName -> viewModel.onRenameComplete(newUri, newName) },
                updateAudioMediaItem = { /* no audio in text activity */ },
                batchDeleteLauncher = batchDeleteLauncher,
                recoverableDeleteLauncher = recoverableDeleteLauncher,
                onPickCustomFolderForCopy = { file ->
                    customPathPicker.launch(com.sza.fastmediasorter.domain.model.FileOperationType.COPY, file)
                },
            ),
        )
    }

    // S0612: Copy/Move destination panels, reusing the shared in-app manager bound to this layout root.
    // The factory supplies the global destination list - there is no resource context here, so
    // getCurrentResourceId returns -1 and that list is shown intact.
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
                override fun shouldShowDestinationPanels(): Boolean = viewModel.state.value.mediaFile != null
            },
            shouldNumberSlots = { false },
            slotKeyGlyph = { null },
        )
    }

    private val networkFileManager: NetworkFileManager by lazy {
        standaloneHostFactory.createNetworkFileManager(
            context = this,
            callback = object : NetworkFileManager.NetworkFileCallback {
                override fun getCurrentResource() = null
                override fun showError(message: String) = showToastError(message)
            }
        )
    }

    // S0872: explicit Lazy so onDestroy can release it only when it was actually created.
    private val translationManagerDelegate = lazy {
        standaloneHostFactory.createTranslationManager(
            context = this,
            callback = object : TranslationManager.TranslationCallback {
                override fun showError(message: String) = showToastError(message)

                override fun showExtensionsRequiredError(message: String) = runOnUiThread {
                    com.sza.fastmediasorter.util.AppErrorNotifier.showWithAction(
                        activity = this@TextStandaloneActivity,
                        message = message,
                        severity = com.sza.fastmediasorter.core.error.ErrorSeverity.CRITICAL,
                        actionLabel = getString(R.string.action_open),
                        onAction = {
                            startActivity(
                                com.sza.fastmediasorter.ui.settings.SettingsActivity.openExtensionsIntent(
                                    this@TextStandaloneActivity
                                )
                            )
                        }
                    )
                }

                // S0393 wave-C: real download prompt so first-use translation doesn't silently no-op.
                override fun showModelDownloadPrompt(
                    languageName: String,
                    onConfirm: () -> Unit,
                    onCancel: () -> Unit
                ) {
                    if (isFinishing || isDestroyed) {
                        onCancel()
                        return
                    }
                    com.google.android.material.dialog.MaterialAlertDialogBuilder(this@TextStandaloneActivity)
                        .setTitle(R.string.download_translation_model_title)
                        .setMessage(getString(R.string.download_translation_model_message, languageName))
                        .setPositiveButton(R.string.ok) { _, _ -> onConfirm() }
                        .setNegativeButton(R.string.cancel) { _, _ -> onCancel() }
                        .setOnCancelListener { onCancel() }
                        .showBoundTo(this@TextStandaloneActivity)
                }
            }
        )
    }
    private val translationManager: TranslationManager by translationManagerDelegate

    private val textViewerManagerDelegate = lazy {
        standaloneHostFactory.createTextViewerManager(
            context = this,
            root = binding.root,
            networkFileManager = networkFileManager,
            coroutineScope = lifecycleScope,
            saveFlow = textEditorSaveFlow,
            callback = object : TextViewerManager.TextViewerCallback {
                override fun showError(message: String) = showToastError(message)
                override fun showTranslationSettingsDialog() { /* not exposed in standalone */ }
                override fun exitFullscreenMode() { /* not exposed in standalone */ }
                override fun setTouchZonesEnabled(enabled: Boolean) { /* not exposed in standalone */ }
                override fun showEncodingDialog() {
                    buildEncodingPickerDialogBuilder(this@TextStandaloneActivity, textViewerManager)
                        .showBoundTo(this@TextStandaloneActivity)
                }
                override fun launchEditorCalculator(initialInput: String) { /* read-only standalone text */ }
                override fun launchSelectionCalculator(initialInput: String) { /* read-only standalone text */ }
                override fun finishActivity() { finish() }
            },
            translationManager = translationManager
        )
    }
    private val textViewerManager: TextViewerManager by textViewerManagerDelegate

    // The shared find panel; this host renders neither PDF nor EPUB.
    private val searchControls: SearchControlsManager by lazy {
        SearchControlsManager(
            safeViews = PlayerBindingSafeViews(binding.root),
            textViewerManagerProvider = { textViewerManager },
            pdfViewerManagerProvider = null,
            epubViewerManagerProvider = null,
            lifecycleScope = lifecycleScope,
            inputMethodManager = getSystemService(InputMethodManager::class.java),
            callback = object : SearchControlsManager.SearchControlsCallback {
                override fun getCurrentMediaFile(): MediaFile? = viewModel.state.value.mediaFile
                override fun scheduleHideControls() = Unit
                override fun onEpubTranslate() = Unit
                override fun showTranslationSettingsDialog() = Unit
            },
        )
    }

    private val pagingControls: StandalonePagingControlsBinder by lazy {
        StandalonePagingControlsBinder(
            viewModel = viewModel,
            btnPrev = binding.btnPagePrev,
            btnNext = binding.btnPageNext,
            btnRandom = binding.btnPageRandom,
            btnSlideshow = binding.btnPageSlideshow,
        )
    }

    /** Path of the file last rendered; lets folder paging swap to a neighbour on change. */
    private var lastShownPath: String? = null

    // S0613: print is a «Send to..» receiver. Implementing SharePrintHost makes the Print row appear,
    // and DocumentPrintHost lets the shared DocumentPrintManager print this host's text file.
    private val documentPrintManager by lazy {
        DocumentPrintManager(host = this, mediaCapabilities = mediaCapabilities)
    }

    override val printHostActivity: AppCompatActivity get() = this
    override val printNetworkFileManager: NetworkFileManager get() = networkFileManager

    // No Office viewer in the text host - only TEXT reaches it, so there is no internal Office print path.
    override fun printOfficeDocument(): Boolean = false
    override fun showPrintMessage(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    override fun printMediaFile(mediaFile: MediaFile): Boolean {
        documentPrintManager.printCurrentFile(mediaFile)
        return true
    }

    override fun getViewBinding(): ActivityStandaloneTextBinding =
        ActivityStandaloneTextBinding.inflate(layoutInflater)

    override fun shouldEnableEdgeToEdge(): Boolean = false

    override fun getInitialFocusView(): View = binding.btnBack

    override fun setupViews() {
        setupWindowAndInsets()
        setupCloseButton()
        setupBackPressHandler()
        setupFileOperationButtons()
        textViewerManager.setupControls()
        // S0920: the standalone text host always shows its own top command panel (with Back), so the
        // shared text-viewer's floating close button is redundant here and only hides the text. It is
        // meant solely for the in-app fullscreen text overlay; keep it hidden by staying in panel mode.
        textViewerManager.updateCloseButtonVisibility(showCommandPanel = true)
        setupTextActionButtons()
        pagingControls.setupClicks()
        setupKeyboardHandler()
        parseIncomingIntent()
    }

    // S0393 wave-C: surface the text-action buttons that TextViewerManager.setupControls() already binds
    // (copy is universal; translate is flavor-gated). Were present-but-gone (dead-weight) before.
    private fun setupTextActionButtons() {
        binding.btnCopyTextCmd.isVisible = true
        binding.btnTranslateTextCmd.isVisible = capabilityAvailability.isTranslationAvailable(this)
        binding.btnSearchTextCmd.isVisible = true
        searchControls.setupSearchPanel()
        binding.btnSearchTextCmd.setOnClickListener { openTextSearch() }
    }

    private fun openTextSearch() {
        // The editor has its own find bar, and the text this panel searches is hidden behind it.
        if (!textViewerManager.isEditorOpen()) searchControls.showSearchPanel()
    }

    // S0393 U4/U5: keyboard / D-pad layer (text-scroll PAGE_UP/DOWN/HOME/END + paging), ported from legacy host.
    private val viewerCommands by lazy {
        com.sza.fastmediasorter.ui.player.standalone.helpers.StandaloneViewerCommandManager(
            host = this,
            viewModel = viewModel,

        )
    }

    private fun setupKeyboardHandler() {
        keyboardHandler = com.sza.fastmediasorter.ui.player.helpers.StandaloneKeyboardManager(
            keyBindingManager = keyBindingManager,
            getCurrentMediaType = { viewModel.state.value.mediaType },
            onDelete = { fileOperations.deleteCurrentFile() },
            onExit = { if (!searchControls.closeIfOpen()) finish() },
            onDocumentSearch = { openTextSearch() },
            onShowRename = { fileOperations.showStandaloneRenameDialog() },
            onShowInfo = { showFileInfo() },
            onToggleCommandPanel = {
                binding.topCommandPanel.isVisible = !binding.topCommandPanel.isVisible
            },
            onToggleFavourite = { viewModel.toggleFavorite() },
            onNextFile = { viewModel.pageNext() },
            onPreviousFile = { viewModel.pagePrevious() },
            onToggleSlideshow = { viewModel.toggleSlideshow() },
            onTextScrollDown = { textViewerManager.scrollDown() },
            onTextScrollUp = { textViewerManager.scrollUp() },
            onTextHome = { textViewerManager.scrollToTop() },
            onTextEnd = { textViewerManager.scrollToBottom() },
            onShowHelp = { com.sza.fastmediasorter.ui.player.helpers.PlayerHelpEntryManager.open(this) },
        ).also {
            it.viewerCommands = viewerCommands
        }.handler.also { it.textInputFocused = { currentFocus?.onCheckIsTextEditor() == true } }
    }

    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent?): Boolean {
        if (::keyboardHandler.isInitialized &&
            keyboardHandler.handleKeyDown(keyCode, event)
        ) {
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun dispatchGenericMotionEvent(event: android.view.MotionEvent): Boolean {
        if (::keyboardHandler.isInitialized &&
            keyboardHandler.handlePointerEvent(window.decorView, event)
        ) {
            return true
        }
        return super.dispatchGenericMotionEvent(event)
    }

    // Standalone text surface routes motion through its own keyboard/pointer handler; the shared
    // gamepad navigation layer must not also move focus here. S0508.
    override fun shouldHandleGamepadNavigation(): Boolean = false

    // S0393: reapply window insets after rotation (configChanges -> no recreate), ported from legacy.
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        // Captured before post: the runnable may run after onDestroy, where reading binding throws.
        val commandPanel = binding.topCommandPanel
        commandPanel.post { commandPanel.requestApplyInsets() }
    }

    private fun setupWindowAndInsets() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        // S0920: keep the OS status bar visible on the dark player chrome (see StandaloneSystemBars).
        com.sza.fastmediasorter.ui.player.helpers.StandaloneSystemBars.showStatusBarWithLightIcons(this)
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
        // S0612: the Copy/Move panels container is the bottom-most child, so the nav-bar inset moves
        // here. When the panels are GONE the 0-height container still reserves the nav gap, keeping the
        // text content above the nav bar; when visible, the destination grids clear it too.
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
    }

    private fun setupCloseButton() {
        binding.btnBack.setImageResource(R.drawable.ic_clear)
        binding.btnBack.setOnClickListener { finish() }
        binding.topCommandPanel.isVisible = true
    }

    private fun setupBackPressHandler() {
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (searchControls.closeIfOpen()) return
                    if (isTaskRoot) {
                        val intent = Intent(
                            this@TextStandaloneActivity,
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
        binding.btnRenameCmd.isVisible = false
        binding.btnRenameCmd.setOnClickListener { fileOperations.showStandaloneRenameDialog() }
        binding.btnInfoCmd.isVisible = true
        binding.btnInfoCmd.setOnClickListener { showFileInfo() }
        binding.btnOverflowMenu.isVisible = true
        binding.btnOverflowMenu.setOnClickListener { anchor ->
            val popup = PopupMenu(this, anchor)
            popup.inflate(R.menu.overflow_menu_standalone_player)
            // S1407: icons off by default on PopupMenu - match the embedded player's rendering.
            popup.applyStandaloneOverflowIcons(anchor.context)
            // S0393: this menu is shared with the image/audio hosts - hide their type-specific items here.
            // S0459 §11.7: "Send to Keep" is dropped from the overflow - the unified Send-to menu
            // (btnShareCmd -> SendToMenuManager) already offers the Keep-text receiver for TEXT content.
            // S1364: hiding menu_edit_section_standalone removes its children with it, so the editing
            // ids are no longer listed individually. That also retires menu_rotate_content_standalone
            // on this host, which rendered but had no branch in the when below - a dead tap.
            listOf(
                R.id.menu_edit_section_standalone,
                R.id.menu_rename_standalone, R.id.menu_autorotate_standalone,
                R.id.menu_black_screen, R.id.menu_google_lens, R.id.menu_youtube_music, R.id.menu_ocr_image,
                R.id.menu_translate_image, R.id.menu_print, R.id.menu_save_frame, R.id.menu_trim_clip,
                R.id.menu_sleep_timer, R.id.menu_lyrics, R.id.menu_playback_speed, R.id.menu_stream_about
            )
                .forEach { popup.menu.findItem(it)?.isVisible = false }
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
                    R.id.menu_stream_share -> {
                        fileOperations.shareCurrentFile()
                        true
                    }
                    else -> false
                }
            }
            popup.show()
        }
    }

    private fun showFileInfo() {
        val file = viewModel.state.value.mediaFile ?: return
        if (isFinishing || isDestroyed) return
        standaloneHostFactory.createFileInfoDialog(context = this, mediaFile = file).show()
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
            Timber.d("TextStandalone: ignoring default-player probe URI, finishing")
            finish()
            return
        }
        // Folder paging enumerates only text neighbours - the only type this host renders.
        viewModel.setHostSupportedTypes(setOf(MediaType.TEXT))
        viewModel.loadFromIncomingUri(uri, intent?.type)
    }

    override fun observeData() {
        collectOnLifecycle(viewModel.state) { state ->
            binding.progressBar.isVisible = state.isLoading
            if (state.isLoading) return@collectOnLifecycle
            state.errorMessage?.let { error ->
                Toast.makeText(this@TextStandaloneActivity, error, Toast.LENGTH_SHORT).show()
                finish()
                return@collectOnLifecycle
            }
            val file = state.mediaFile ?: return@collectOnLifecycle
            val type = state.mediaType ?: return@collectOnLifecycle
            if (type != MediaType.TEXT) {
                Toast.makeText(
                    this@TextStandaloneActivity,
                    R.string.unsupported_format_use_external_player,
                    Toast.LENGTH_SHORT
                ).show()
                finish()
                return@collectOnLifecycle
            }
            if (file.path != lastShownPath) {
                // S0393 wave-C: allow editing for writable local text files (content-URI opens stay read-only).
                val writable = file.path.startsWith("/") && withContext(Dispatchers.IO) {
                    runCatching { java.io.File(file.path).canWrite() }.getOrDefault(false)
                }
                searchControls.closeIfOpen()
                textViewerManager.displayText(file, isWritable = writable)
                binding.btnEditTextCmd.isVisible = writable
                destinationButtonsManager.populateDestinationButtons()
                lastShownPath = file.path
            }
            pagingControls.applyState(state.supportsFolderPaging, state.isSlideshowActive)
            updateRenameButtonVisibility()
        }
        collectOnLifecycle(viewModel.isFavorite) { isFav ->
            binding.btnFavorite.setImageResource(
                if (isFav) R.drawable.ic_star_filled else R.drawable.ic_star_outline
            )
        }
        collectOnLifecycle(viewModel.messageFlow) { message ->
            Toast.makeText(this@TextStandaloneActivity, message, Toast.LENGTH_SHORT).show()
        }
    }

    private fun updateRenameButtonVisibility() = fileOperations.updateRenameButtonVisibility()

    private fun showToastError(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    override fun onPause() {
        if (textViewerManagerDelegate.isInitialized()) textViewerManager.flushUnsavedDraft()
        super.onPause()
    }

    override fun onDestroy() {
        if (textViewerManagerDelegate.isInitialized()) textViewerManager.release()
        // S0872: TextViewerManager.release() never touches translationManager - release it here, only if built.
        if (translationManagerDelegate.isInitialized()) translationManager.release()
        super.onDestroy()
    }
}
