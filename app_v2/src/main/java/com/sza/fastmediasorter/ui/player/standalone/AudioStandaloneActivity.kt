package com.sza.fastmediasorter.ui.player.standalone

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.view.View
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.widget.PopupMenu
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.capability.MediaCapabilities
import com.sza.fastmediasorter.core.ui.BaseActivity
import com.sza.fastmediasorter.databinding.ActivityStandaloneAudioBinding
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.StereoMode
import com.sza.fastmediasorter.ui.player.DefaultPlayerProbe
import com.sza.fastmediasorter.ui.player.PlaybackControlDialogFragment
import com.sza.fastmediasorter.ui.player.StandalonePlayerViewModel
import com.sza.fastmediasorter.ui.player.VideoTrackSelectionManager
import com.sza.fastmediasorter.ui.player.contracts.PlayerHostCapabilities
import com.sza.fastmediasorter.ui.player.contracts.VideoPlayerHandle
import com.sza.fastmediasorter.ui.player.helpers.PlayerKeyboardHandler
import com.sza.fastmediasorter.ui.player.helpers.StandaloneFileOperationsHandler
import com.sza.fastmediasorter.ui.player.helpers.StandaloneKeyboardManager
import com.sza.fastmediasorter.ui.player.helpers.StandaloneViewManager
import com.sza.fastmediasorter.ui.player.standalone.helpers.StreamAudioModeManager
import com.sza.fastmediasorter.util.showBoundTo
import com.sza.fastmediasorter.utils.collectOnLifecycle
import com.sza.fastmediasorter.utils.getStatusBarHeightSafe
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

/**
 * S0380: specialized standalone activity for audio files opened from external intents.
 * Inflates a trimmed layout (no image/video-gesture/pdf/epub/text/office view hierarchies) and drives
 * only the audio path of the shared [StandaloneViewManager] (ADR-2 Unified Playback Logic): the
 * background [com.sza.fastmediasorter.ui.player.helpers.AudioServiceController] feeds a [Player] into
 * the root-based playerView. Non-audio URIs are rejected with the unsupported-format toast.
 * File operations / favourite reuse the shared standalone helpers + ViewModel.
 */
@SuppressLint("UnsafeIntentLaunch")
@AndroidEntryPoint
class AudioStandaloneActivity :
    BaseActivity<ActivityStandaloneAudioBinding>(), PlayerHostCapabilities {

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
    // behind the factory, which builds each manager itself (Rule 3). The lazy-instantiation property the old
    // block documented survives inside it: `StandaloneNetworkClients` still holds every heavy client as
    // `dagger.Lazy`, so a local/content URI still pays for none of them. The lyrics lookup was the one field
    // this host actually called, so it moved to the ViewModel instead.
    @Inject lateinit var standaloneHostFactory: StandaloneHostFactory

    @Inject lateinit var keyBindingManager: com.sza.fastmediasorter.core.input.KeyBindingManager

    @Inject lateinit var mediaCapabilities: MediaCapabilities

    // S0393 U4/U5: keyboard / D-pad layer (audio transport + paging), ported from legacy host.
    private lateinit var keyboardHandler: PlayerKeyboardHandler

    private val viewManager: StandaloneViewManager by lazy {
        // binding intentionally omitted: this trimmed layout never opens document viewers.
        standaloneHostFactory.createViewManager(
            activity = this,
            root = binding.root,
            lifecycleScope = lifecycleScope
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

    /** Path of the file last handed to the viewManager; lets folder paging re-render on change. */
    private var lastShownPath: String? = null

    // S1143: stream mode - the host renders the reduced live-channel surface instead of a file.
    private var streamMode = false

    private val streamModeManager: StreamAudioModeManager by lazy {
        StreamAudioModeManager(
            activity = this,
            root = binding.root,
            lifecycleScope = lifecycleScope,
            lyricsManager = lyricsManager,
            standaloneHostFactory = standaloneHostFactory,
            getPlayer = { binding.playerView.player ?: viewManager.getPlayer(viewModel.state.value.mediaType) },
            onShowPlaybackSpeedDialog = ::showPlaybackSpeedDialog,
            onShowSleepTimerDialog = ::showSleepTimerDialog,
        )
    }

    private val lyricsManager: com.sza.fastmediasorter.ui.player.helpers.LyricsManager by lazy {
        standaloneHostFactory.createLyricsManager(
            activity = this,
            root = binding.root,
            lifecycleScope = lifecycleScope
        )
    }

    /** Backs the runtime [supportsFolderPaging] capability; updated from VM state. */
    private var folderPagingEnabled = false

    private val fileOperations: StandaloneFileOperationsHandler by lazy {
        standaloneHostFactory.createFileOperationsHandler(
            activity = this,
            root = binding.root,
            callbacks = StandaloneFileOpsCallbacks(
                getCurrentMediaFile = { viewModel.state.value.mediaFile },
                onRenameComplete = ::handleRenameComplete,
                // A SAF rename must keep the background-service playback uninterrupted.
                updateAudioMediaItem = { newUri -> viewManager.updateAudioMediaItem(newUri) },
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

    // S0438: a player host keeps the screen on when either the global or the dependent player setting is on.
    override fun keepScreenAwakeFor(settings: AppSettings): Boolean =
        settings.preventSleep || settings.keepScreenOnPlayer

    override fun getViewBinding(): ActivityStandaloneAudioBinding =
        ActivityStandaloneAudioBinding.inflate(layoutInflater)

    // This activity owns its insets handling - skip global edge-to-edge.
    override fun shouldEnableEdgeToEdge(): Boolean = false

    // Keep the audio wave backdrop full-bleed on TV.
    override val applyTvOverscanSafeArea: Boolean = false

    override fun getInitialFocusView(): View = binding.btnBack

    override fun setupViews() {
        setupWindowAndInsets()
        setupCloseButton()
        setupBackPressHandler()
        setupPlaybackControls()
        setupKeyboardHandler()
        parseIncomingIntent()
        if (streamMode) {
            streamModeManager.apply()
            streamModeManager.setupControls()
        } else {
            setupFileOperationButtons()
            pagingControls.setupClicks()
        }
    }

    // S0393: playback-speed picker for the audio lane (replaces the legacy speed control).
    private fun showPlaybackSpeedDialog() {
        val player = viewManager.getPlayer(viewModel.state.value.mediaType) ?: return
        val speeds = floatArrayOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
        val labels = speeds.map { "${it}x" }.toTypedArray()
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle(R.string.cd_playback_speed)
            .setItems(labels) { _, which -> player.setPlaybackSpeed(speeds[which]) }
            .setNegativeButton(R.string.cancel, null)
            .showBoundTo(this@AudioStandaloneActivity)
    }

    // The audio lane reuses the shared PlayerView controller layout, so the gear button must be
    // wired explicitly in this specialized host as well.
    private fun setupPlaybackControls() {
        binding.playerView.findViewById<android.widget.ImageButton>(R.id.btnPlaybackControl)?.apply {
            setOnClickListener { showPlaybackControlDialog() }
            contentDescription = getString(R.string.control)
        }
    }

    private fun showPlaybackControlDialog() {
        if (isFinishing || isDestroyed) return
        if (viewModel.state.value.mediaType != MediaType.AUDIO) return
        val fragmentManager = supportFragmentManager
        if (fragmentManager.isStateSaved) return
        if (fragmentManager.findFragmentByTag(PlaybackControlDialogFragment.TAG) != null) return
        PlaybackControlDialogFragment().show(
            fragmentManager,
            PlaybackControlDialogFragment.TAG
        )
    }

    // S0393 wave-C: lyrics search via SearchLyricsUseCase, shown in a scrollable dialog.
    private fun showLyrics() {
        val file = viewModel.state.value.mediaFile ?: return
        lifecycleScope.launch {
            val text = viewModel.findLyricsFor(file).getOrNull()
            if (!text.isNullOrBlank()) {
                com.sza.fastmediasorter.ui.dialog.ScrollableTextDialog.show(
                    this@AudioStandaloneActivity,
                    title = getString(R.string.lyrics),
                    message = text
                )
            } else {
                Toast.makeText(this@AudioStandaloneActivity, R.string.lyrics_not_found, Toast.LENGTH_SHORT).show()
            }
        }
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
                    viewManager.getPlayer(viewModel.state.value.mediaType)?.pause()
                    Toast.makeText(this@AudioStandaloneActivity, R.string.menu_sleep_timer, Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .showBoundTo(this@AudioStandaloneActivity)
    }

    // S0393 wave-C: search the current track in YouTube Music (app if installed, else browser).
    private fun searchInYouTubeMusic() {
        val file = viewModel.state.value.mediaFile ?: return
        val query = file.name.substringBeforeLast('.')
        val uri = Uri.parse("https://music.youtube.com/search?q=" + Uri.encode(query))
        try {
            val app = Intent(Intent.ACTION_VIEW, uri).setPackage("com.google.android.apps.youtube.music")
            if (app.resolveActivity(packageManager) != null) {
                startActivity(app)
            } else {
                startActivity(Intent(Intent.ACTION_VIEW, uri))
            }
        } catch (e: Exception) {
            Timber.e(e, "AudioStandalone: YouTube Music search failed")
            Toast.makeText(this, R.string.search_in_youtube_music_no_app, Toast.LENGTH_SHORT).show()
        }
    }

    private val viewerCommands by lazy {
        com.sza.fastmediasorter.ui.player.standalone.helpers.StandaloneViewerCommandManager(
            host = this,
            viewModel = viewModel,
            getPlayer = { viewManager.getPlayer(viewModel.state.value.mediaType) },
            applyRotation = { viewManager.setContentRotationDegrees(it) },

        )
    }

    private fun setupKeyboardHandler() {
        keyboardHandler = StandaloneKeyboardManager(
            keyBindingManager = keyBindingManager,
            getActivePlayer = { viewManager.getPlayer(viewModel.state.value.mediaType) },
            getCurrentMediaType = { viewModel.state.value.mediaType },
            onDelete = { if (!streamMode) fileOperations.deleteCurrentFile() },
            onExit = { finish() },
            onShowRename = { if (!streamMode) fileOperations.showStandaloneRenameDialog() },
            onShowInfo = { if (!streamMode) showFileInfo() },
            onToggleCommandPanel = {
                binding.topCommandPanel.isVisible = !binding.topCommandPanel.isVisible
            },
            onToggleFavourite = { if (!streamMode) viewModel.toggleFavorite() },
            onNextFile = { if (!streamMode) viewModel.pageNext() },
            onPreviousFile = { if (!streamMode) viewModel.pagePrevious() },
            onToggleSlideshow = { if (!streamMode) viewModel.toggleSlideshow() },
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

    // Standalone player surface routes motion through its own keyboard/pointer handler; the shared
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
        // S0612: the Copy/Move panels container is the bottom-most child, so the nav-bar inset moves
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
                    if (isTaskRoot) {
                        val intent = Intent(
                            this@AudioStandaloneActivity,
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
        // A narrow screen scrolls the row; the hidden commands must not show as half an icon.
        binding.topCommandScroll.showWholeButtonsOnly()
        binding.btnOverflowMenu.isVisible = true
        binding.btnOverflowMenu.setOnClickListener { anchor ->
            val popup = PopupMenu(this, anchor)
            popup.inflate(R.menu.overflow_menu_standalone_player)
            // S1407: icons off by default on PopupMenu - match the embedded player's rendering.
            popup.applyStandaloneOverflowIcons(anchor.context)
            // S0393: shared menu - hide image/video-only items; keep audio items (YouTube/lyrics/sleep).
            // S1364: hiding menu_edit_section_standalone removes its children with it, so the editing
            // ids are no longer listed individually. That also retires menu_rotate_content_standalone
            // on this host, which rendered but had no branch in the when below - a dead tap, and
            // meaningless for audio, which has no frame to rotate.
            listOf(
                R.id.menu_edit_section_standalone,
                R.id.menu_rename_standalone, R.id.menu_autorotate_standalone,
                R.id.menu_black_screen, R.id.menu_google_lens, R.id.menu_ocr_image,
                R.id.menu_translate_image, R.id.menu_print, R.id.menu_save_frame,
                R.id.menu_stream_about
            )
                .forEach { popup.menu.findItem(it)?.isVisible = false }
            popup.menu.findItem(R.id.menu_trim_clip)?.isVisible = mediaCapabilities.supportsAudio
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
                    R.id.menu_youtube_music -> {
                        searchInYouTubeMusic()
                        true
                    }
                    R.id.menu_lyrics -> {
                        showLyrics()
                        true
                    }
                    R.id.menu_sleep_timer -> {
                        showSleepTimerDialog()
                        true
                    }
                    R.id.menu_playback_speed -> {
                        showPlaybackSpeedDialog()
                        true
                    }
                    R.id.menu_trim_clip -> {
                        openClipTrimmerForCurrentAudio()
                        true
                    }
                    else -> false
                }
            }
            popup.show()
        }
    }

    private fun openClipTrimmerForCurrentAudio() {
        val file = viewModel.state.value.mediaFile ?: return
        startActivity(
            com.sza.fastmediasorter.ui.trim.ClipTrimActivity.createIntent(
                context = this,
                source = com.sza.fastmediasorter.domain.model.ClipTrimSource(
                    sourcePath = file.contentUri ?: file.path,
                    displayName = file.name,
                    mediaKind = com.sza.fastmediasorter.domain.model.ClipMediaKind.AUDIO,
                    fileSize = file.size,
                    isLiveStream = false,
                    resourceId = null,
                    canTrashOriginal = false,
                ),
            )
        )
    }

    private fun showFileInfo() {
        val file = viewModel.state.value.mediaFile ?: return
        if (isFinishing || isDestroyed) return
        standaloneHostFactory.createFileInfoDialog(context = this, mediaFile = file).show()
    }

    private fun parseIncomingIntent() {
        if (!parseStreamIntent()) parseFileIntent()
    }

    private fun parseFileIntent() {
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
            Timber.d("AudioStandalone: ignoring default-player probe URI, finishing")
            finish()
            return
        }
        // Folder paging enumerates only audio neighbours - the only type this host renders.
        viewModel.setHostSupportedTypes(setOf(MediaType.AUDIO))
        viewModel.loadFromIncomingUri(uri, intent?.type)
    }

    /**
     * S1143: consumes the stream-mode extras and reports whether this launch is a live channel.
     * The channel kind is already known from the catalog row, so the URI-type sniffing that rejects
     * non-audio content is skipped here rather than being taught about http addresses.
     */
    private fun parseStreamIntent(): Boolean {
        val incoming = intent?.takeIf { it.getBooleanExtra(EXTRA_STREAM_MODE, false) } ?: return false
        val url = incoming.getStringExtra(EXTRA_STREAM_URL)
        if (url.isNullOrBlank()) {
            Toast.makeText(this, R.string.error_opening_file_simple, Toast.LENGTH_SHORT).show()
            finish()
        } else {
            streamMode = true
            val name = incoming.getStringExtra(EXTRA_STREAM_NAME)
            streamModeManager.streamChannelId = incoming.getStringExtra(EXTRA_STREAM_ID)
            streamModeManager.streamUrl = url
            streamModeManager.streamName = name
            playStreamAudio(url, name ?: url)
        }
        return true
    }

    private fun playStreamAudio(url: String, displayName: String) {
        val streamFile = MediaFile(
            name = displayName,
            path = url,
            type = MediaType.AUDIO,
            size = 0L,
            createdDate = 0L,
        )
        lastShownPath = url
        viewManager.show(streamFile, MediaType.AUDIO)
        streamModeManager.startVisualizer()
        lifecycleScope.launch {
            while (isActive && binding.playerView.player == null) {
                kotlinx.coroutines.delay(STREAM_PLAYER_ATTACH_POLL_MS)
            }
            binding.playerView.player?.let { player ->
                streamModeManager.attachPlayer(player)
            }
        }
    }

    override fun observeData() {
        collectOnLifecycle(viewModel.state) { state ->
            binding.progressBar.isVisible = state.isLoading
            if (state.isLoading) return@collectOnLifecycle
            state.errorMessage?.let { error ->
                Toast.makeText(this@AudioStandaloneActivity, error, Toast.LENGTH_SHORT).show()
                finish()
                return@collectOnLifecycle
            }
            val file = state.mediaFile ?: return@collectOnLifecycle
            val type = state.mediaType ?: return@collectOnLifecycle
            if (type != MediaType.AUDIO) {
                // Image/video + documents are other lanes - reject here, mirroring PhotoVideo/Text.
                Toast.makeText(
                    this@AudioStandaloneActivity,
                    R.string.unsupported_format_use_external_player,
                    Toast.LENGTH_SHORT
                ).show()
                finish()
                return@collectOnLifecycle
            }
            if (!streamMode) {
                if (file.path != lastShownPath) {
                    viewManager.show(file, MediaType.AUDIO)
                    lastShownPath = file.path
                    destinationButtonsManager.populateDestinationButtons()
                }
                showFileName(file)
                folderPagingEnabled = state.supportsFolderPaging
                pagingControls.applyState(state.supportsFolderPaging, state.isSlideshowActive)
                updateRenameButtonVisibility()
            }
        }
        collectOnLifecycle(viewModel.isFavorite) { isFav ->
            if (!streamMode) {
                binding.btnFavorite.setImageResource(
                    if (isFav) R.drawable.ic_star_filled else R.drawable.ic_star_outline
                )
                binding.btnFavorite.contentDescription = getString(
                    if (isFav) R.string.cd_remove_from_favorites else R.string.cd_add_to_favorites
                )
            }
        }
        collectOnLifecycle(viewModel.messageFlow) { message ->
            Toast.makeText(this@AudioStandaloneActivity, message, Toast.LENGTH_SHORT).show()
        }
        if (streamMode) {
            collectOnLifecycle(streamModeManager.metadata) { meta ->
                streamModeManager.renderTrackInfo(
                    meta,
                    streamModeManager.streamName ?: streamModeManager.streamUrl ?: ""
                )
                streamModeManager.checkLyricsAutoRefresh(meta)
            }
        }
    }

    // A file without embedded artwork draws only the note, so this block is what says which file plays.
    private fun showFileName(file: MediaFile) {
        binding.tvStreamTrackTitle.text = file.name
        binding.tvStreamTrackArtist.isVisible = false
        binding.streamTrackInfoContainer.isVisible = true
    }

    private fun updateRenameButtonVisibility() {
        if (!streamMode) {
            fileOperations.updateRenameButtonVisibility()
        }
    }

    private fun handleRenameComplete(newUri: Uri, newName: String) {
        lastShownPath = newUri.toString()
        viewModel.onRenameComplete(newUri, newName)
    }

    // ── Lifecycle ─────────────────────────────────────────────────────────────

    override fun onResumeWithViews() {
        viewManager.onResume()
    }

    override fun onPause() {
        viewManager.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        if (streamMode) {
            streamModeManager.detachPlayer()
            streamModeManager.stopVisualizer()
            lyricsManager.release()
        }
        // release() stops + releases the background AudioServiceController, so no direct service wiring.
        viewManager.release()
        super.onDestroy()
    }

    // ── PlayerHostCapabilities ──────────────────────────────────────────────────

    override val supportsListNavigation: Boolean = false

    // Slideshow auto-advance steps through the enumerated folder list, so it tracks folder paging.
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

    override fun setStereoMode(mode: StereoMode) = viewModel.setStereoMode(mode)
    override fun rememberStereoModeForCurrentFile(mode: StereoMode) =
        viewModel.rememberStereoModeForCurrentFile(mode)

    // Audio still uses the shared playback-control dialog, which reads speed from this handle.
    override val videoPlayerHandle: VideoPlayerHandle by lazy {
        object : VideoPlayerHandle {
            override fun getAvailableAudioTracks(): List<VideoTrackSelectionManager.TrackInfo> = emptyList()

            override fun selectAudioTrack(groupIndex: Int, trackIndex: Int) = Unit

            override fun getAvailableSubtitleTracks(): List<VideoTrackSelectionManager.TrackInfo> = emptyList()

            override fun selectSubtitleTrack(groupIndex: Int, trackIndex: Int) = Unit

            override fun getHueAdjustmentDegrees(): Float = 0f

            override fun setHueAdjustmentDegrees(degrees: Float) = Unit

            override fun getBrightnessProgress(): Int = 50

            override fun setBrightnessProgress(progress: Int) = Unit

            override fun getBrightnessPercentOffset(): Int = 0

            override fun getPlaybackSpeed(): Float =
                viewManager.getPlayer(viewModel.state.value.mediaType)?.playbackParameters?.speed ?: 1.0f

            override fun setPlaybackSpeed(speed: Float) {
                viewManager.getPlayer(viewModel.state.value.mediaType)?.setPlaybackSpeed(speed)
            }
        }
    }

    // The shared playback-control dialog (which reads this flag) is not wired in this trimmed lane.
    override val isAudioServiceActive: Boolean = false

    // S2907: player volume for the playback-control dialog.
    override fun getPlayerVolume(): Float =
        viewManager.getPlayer(viewModel.state.value.mediaType)?.volume ?: 1f

    override fun setPlayerVolume(volume: Float) {
        viewManager.getPlayer(viewModel.state.value.mediaType)?.volume = volume
    }

    override fun showMessage(message: String) = viewModel.showMessage(message)

    override fun requestFinishAfterDelete() = finish()

    companion object {
        private const val STREAM_PLAYER_ATTACH_POLL_MS = 50L
        private const val EXTRA_STREAM_MODE = "com.sza.fastmediasorter.extra.STREAM_MODE"
        private const val EXTRA_STREAM_ID = "com.sza.fastmediasorter.extra.STREAM_ID"
        private const val EXTRA_STREAM_URL = "com.sza.fastmediasorter.extra.STREAM_URL"
        private const val EXTRA_STREAM_NAME = "com.sza.fastmediasorter.extra.STREAM_NAME"

        /**
         * S1143: opens an audio channel in this host's reduced stream mode. Explicit and non-exported -
         * the exported legacy alias carries no visualizer, lyrics or sleep timer (strategic ADR-1a).
         */
        fun createStreamIntent(
            context: Context,
            channelId: String,
            url: String,
            displayName: String,
        ): Intent = Intent(context, AudioStandaloneActivity::class.java)
            .putExtra(EXTRA_STREAM_MODE, true)
            .putExtra(EXTRA_STREAM_ID, channelId)
            .putExtra(EXTRA_STREAM_URL, url)
            .putExtra(EXTRA_STREAM_NAME, displayName)
    }
}
