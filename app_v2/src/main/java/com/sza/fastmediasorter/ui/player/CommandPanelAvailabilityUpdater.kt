package com.sza.fastmediasorter.ui.player

import android.app.Activity
import android.view.View
import androidx.core.view.isVisible
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.capability.MediaCapabilities
import com.sza.fastmediasorter.core.cast.CastController
import com.sza.fastmediasorter.core.compat.MultiWindowCapabilityDetector
import com.sza.fastmediasorter.databinding.ActivityPlayerUnifiedBinding
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.SyntheticResourceIds
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.ui.player.helpers.CommandPanelLayoutPlanner
import com.sza.fastmediasorter.ui.player.helpers.PlayerBindingSafeViews
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Computes per-state permissions + adaptive button visibility for [CommandPanelController]. Extracted from `CommandPanelController.updateCommandAvailability` to keep the host class under the 1000-LOC budget. */
internal class CommandPanelAvailabilityUpdater(
    private val binding: ActivityPlayerUnifiedBinding,
    private val safeViews: PlayerBindingSafeViews,
    private val planner: CommandPanelLayoutPlanner,
    private val mediaCapabilities: MediaCapabilities,
    private val bigButtonsModeManager: com.sza.fastmediasorter.ui.player.helpers.PlayerBigButtonsModeManager,
    private val settingsRepository: SettingsRepository,
    private val coroutineScope: CoroutineScope,
    private val bigButtonsMode: Boolean,
    private val getIsLandscapeMode: () -> Boolean,
    private val getCastMediaManager: () -> CastController?,
    private val getAllowVrLaunch: () -> Boolean,
    private val shouldShowRandomNavigation: (com.sza.fastmediasorter.domain.model.ResourceProfile?) -> Boolean,
    private val isWifiConnected: (android.content.Context) -> Boolean,
    private val getOverflowableButtons: () -> List<android.view.View>,
    private val barViewForCommand: (CommandPanelLayoutPlanner.PlayerCommand) -> android.view.View?,
    private val resolveAvailableCenterWidthPx: () -> Int,
    private val resolveBigButtonsTopPanelSlotCount: () -> Int,
    private val bigButtonsFixedButtons: () -> List<android.view.View>,
    private val updateBigButtonsTopPanelContentDescriptions: (Int) -> Unit,
    private val updateSlideshowButtonColor: (Boolean) -> Unit,
    private val syncBigButtonsTopPanelLayout: () -> Unit,
    private val onCachedStateChange: (PlayerViewModel.PlayerState) -> Unit,
    private val getLastKnownFavoriteVisible: () -> Boolean,
    private val setLastKnownFavoriteVisible: (Boolean) -> Unit,
    private val getLastKnownAllowSeparateWindow: () -> Boolean,
    private val setLastKnownAllowSeparateWindow: (Boolean) -> Unit,
    private val setLatestBigButtonsBarCommands: (List<CommandPanelLayoutPlanner.PlayerCommand>) -> Unit,
    private val setLatestOverflowCommands: (List<CommandPanelLayoutPlanner.PlayerCommand>) -> Unit,
    private val reTriggerUpdate: (PlayerViewModel.PlayerState) -> Unit,
) {

    /** Overridden in unit tests to inject deterministic SAF permission probes. */
    var resolvePermissionsAsync: suspend (
        android.content.Context,
        com.sza.fastmediasorter.domain.model.MediaResource?,
        String,
    ) -> PlayerFilePermissions = ::resolvePlayerFilePermissionsAsync

    // S3790: the SAF read probe is a binder IPC, so the synchronous pass answers from the probe-free
    // snapshot and the IO probe re-runs the update once it lands. Cached per (resource, path).
    private var latestState: PlayerViewModel.PlayerState? = null
    private var lastProbedPermissionKey: String? = null
    private var lastProbedPermissions: PlayerFilePermissions? = null
    private var permissionProbeInFlight = false

    /** Supplied by [CommandPanelController] so TV mode hides touch-only image edit controls. */
    var isTvModeProvider: () -> Boolean = { false }

    /** Supplied by [CommandPanelController] so animated play/pause appears only for decoded animated images. */
    var isAnimatedContentProvider: () -> Boolean = { false }

    /** Supplied by [CommandPanelController] so PiP keeps destination panels hidden across async updates. */
    var isInPipModeProvider: () -> Boolean = { false }

    /** Supplied by [CommandPanelController] so watched exchange broadcasts show exchange cast without Wi-Fi/Cast. */
    var isExchangeBroadcastCastAvailableProvider: (String) -> Boolean = { false }
        set(value) {
            field = value
            planner.isExchangeBroadcastCastAvailableProvider = value
        }

    fun update(state: PlayerViewModel.PlayerState) {
        latestState = state
        onCachedStateChange(state)
        val currentFile = state.currentFile ?: return
        val resource = state.resource
        val isReadOnly = resource?.isReadOnly == true
        val permissionKey = "${resource?.id}:${currentFile.path}"
        val probed = lastProbedPermissions?.takeIf { lastProbedPermissionKey == permissionKey }
        val permissions = probed ?: playerFilePermissionsWithoutSafProbe(resource, currentFile.path)
        if (probed == null && !permissionProbeInFlight) {
            permissionProbeInFlight = true
            coroutineScope.launch {
                val resolved = try {
                    resolvePermissionsAsync(binding.root.context, resource, currentFile.path)
                } finally {
                    permissionProbeInFlight = false
                }
                lastProbedPermissionKey = permissionKey
                lastProbedPermissions = resolved
                // Re-trigger with the latest state rather than the captured one so a fast file
                // switch never restores stale buttons or skips probing the new current file.
                latestState?.let(reTriggerUpdate)
            }
        }
        val canWrite = permissions.canWrite
        val canRead = permissions.canRead

        // Audio files force-show the command panel regardless of state.showCommandPanel.
        val isAudioFile = currentFile.type == MediaType.AUDIO
        val effectiveShowCommandPanel = state.showCommandPanel || isAudioFile
        val isLandscapeMode = getIsLandscapeMode()
        val showInLandscape = effectiveShowCommandPanel && isLandscapeMode
        val showInPortrait = effectiveShowCommandPanel && !isLandscapeMode
        val showRandomNavigation = shouldShowRandomNavigation(resource?.profile)
        val isImage = currentFile.type == MediaType.IMAGE || currentFile.type == MediaType.GIF
        val isVideo = currentFile.type == MediaType.VIDEO || currentFile.type == MediaType.AUDIO
        val isPdf = currentFile.type == MediaType.PDF
        val isText = currentFile.type == MediaType.TEXT
        val isEpub = currentFile.type == MediaType.EPUB
        val isAudio = currentFile.type == MediaType.AUDIO
        // S0631: a live video stream has no slideshow - suppress it in portrait and big-buttons modes
        // (landscape is handled by the dedicated stream branch in applyLandscapeLayout).
        val isStreamVideo = state.isLiveVideoStream
        val showSlideshow = (isImage || isVideo) && !isStreamVideo

        binding.btnBack.isVisible = effectiveShowCommandPanel
        binding.btnPreviousCmd.isVisible = effectiveShowCommandPanel
        binding.btnNextCmd.isVisible = effectiveShowCommandPanel
        if (effectiveShowCommandPanel) {
            binding.btnFavorite.setImageResource(
                if (currentFile.isFavorite) R.drawable.ic_star_filled else R.drawable.ic_star_outline
            )
        }

        if (effectiveShowCommandPanel) {
            coroutineScope.launch {
                val settings = settingsRepository.getSettings().first()
                val activity = binding.root.context as? Activity
                val runtimeMultiWindow =
                    activity?.let { MultiWindowCapabilityDetector.isMultiWindowActiveNow(it) } ?: false
                val shouldAllowSeparateWindow = settings.allowSeparateWindow || runtimeMultiWindow
                withContext(Dispatchers.Main) {
                    val currentState = latestState ?: return@withContext
                    // S0631: a live video stream is not a managed file - favorite never applies, so it must
                    // not re-appear via this async pass after the layout hid it.
                    val shouldShowFavorite =
                        (settings.enableFavorites || currentState.resource?.id == SyntheticResourceIds.FAVORITES) &&
                            !currentState.isLiveVideoStream
                    val favoriteChanged = getLastKnownFavoriteVisible() != shouldShowFavorite
                    val separateChanged = getLastKnownAllowSeparateWindow() != shouldAllowSeparateWindow
                    setLastKnownFavoriteVisible(shouldShowFavorite)
                    setLastKnownAllowSeparateWindow(shouldAllowSeparateWindow)
                    if (favoriteChanged || separateChanged) {
                        reTriggerUpdate(currentState)
                    } else if (getIsLandscapeMode()) {
                        val currentEffectiveShow =
                            currentState.showCommandPanel || currentState.currentFile?.type == MediaType.AUDIO
                        if (currentEffectiveShow) {
                            binding.btnFavorite.isVisible = shouldShowFavorite
                        }
                    }
                }
            }
        }

        if (bigButtonsMode && effectiveShowCommandPanel) {
            applyBigButtonsLayout(state, canWrite, canRead, showSlideshow, showRandomNavigation)
        } else if (showInPortrait) {
            applyPortraitLayout(state, canWrite, canRead, showSlideshow, showRandomNavigation)
        } else if (showInLandscape) {
            // S3790: the media-kind flags travel as one value so the call site cannot transpose them.
            val kinds = LandscapeMediaKinds(
                isReadOnly = isReadOnly,
                isImage = isImage,
                isVideo = isVideo,
                isPdf = isPdf,
                isText = isText,
                isEpub = isEpub,
                isAudio = isAudio,
            )
            applyLandscapeLayout(state, canWrite, canRead, kinds, showRandomNavigation, currentFile)
        } else {
            setLatestBigButtonsBarCommands(emptyList())
            binding.btnPlayPauseCmd.isVisible = false
            safeViews.btnOverflowMenu.isVisible = false
            setLatestOverflowCommands(emptyList())
            getOverflowableButtons().forEach { it.isVisible = false }
        }

        binding.btnBack.isEnabled = true
        binding.btnPreviousCmd.isEnabled = true
        binding.btnNextCmd.isEnabled = true
        binding.btnRandomCmd.isEnabled = state.files.size > 1
        val canChangeFile = canWrite && canRead
        val permissionsSettled = probed != null
        applyFileActionState(binding.btnDeleteCmd, canChangeFile && state.allowDelete, permissionsSettled)
        applyFileActionState(safeViews.btnRenameCmd, canChangeFile && state.allowRename, permissionsSettled)
        binding.btnPlayPauseCmd.isEnabled = true
        binding.btnSlideshowCmd.isEnabled = true
        updateSlideshowButtonColor(state.isSlideShowActive)
        updateCastButtonLabel(currentFile.path)

        val hasCopyButtons = safeViews.copyToButtonsGrid.childCount > 0
        val hasMoveButtons = safeViews.moveToButtonsGrid.childCount > 0
        // S0642: copy-to / move-to destination groups are file operations - inapplicable to a live
        // video stream (it is not a managed file). They sit on their own panel, outside the command
        // profile filter (S0631), so gate them here too.
        // S0741: an active image-edit overlay (draw/crop) immersive-hides these panels; this async
        // availability pass (also re-entered at the tail of populateDestinationButtons) must not
        // re-show them over the overlay. Only the destination panels need this gate - the rest of
        // the command panel is hidden with the topCommandPanel container by PlayerImmersiveModeManager.
        val editOverlayActive =
            state.imageEditMode != com.sza.fastmediasorter.ui.player.state.PlayerImageEditMode.NONE
        // The image viewer's centre-tap toggle hides these panels with the top panel.
        val chromeHidden = state.commandChromeHidden && isImage
        val inPipMode = isInPipModeProvider()
        val copyPanelVisible = !inPipMode && effectiveShowCommandPanel && state.enableCopying &&
            hasCopyButtons && !state.isLiveVideoStream && !editOverlayActive && !chromeHidden
        val movePanelVisible = !inPipMode && effectiveShowCommandPanel && state.enableMoving &&
            hasMoveButtons && canWrite && !state.isLiveVideoStream && !editOverlayActive && !chromeHidden
        safeViews.copyToPanel.isVisible = copyPanelVisible
        safeViews.moveToPanel.isVisible = movePanelVisible

        // Force layout recalc when panels appear - mediaContentArea weight=1 takes all space, LinearLayout doesn't recalc on its own (same fix as updateSystemBarsForPlayer post-exitFullscreen).
        if (copyPanelVisible || movePanelVisible) {
            binding.root.post {
                binding.mediaContentArea.requestLayout()
                safeViews.copyToPanel.requestLayout()
                safeViews.moveToPanel.requestLayout()
                binding.root.requestLayout()
                binding.root.requestApplyInsets()
            }
        }
        if (bigButtonsMode) syncBigButtonsTopPanelLayout()
    }

    /**
     * The panel tints have no disabled colour, so an unavailable action is dimmed here. While the
     * permission probe is still running the button stays undimmed, or it would blink on every file change.
     */
    private fun applyFileActionState(button: View, enabled: Boolean, permissionsSettled: Boolean) {
        button.isEnabled = enabled
        button.alpha = if (enabled || !permissionsSettled) ENABLED_ALPHA else DISABLED_ALPHA
    }

    private fun updateCastButtonLabel(path: String) {
        val labelRes = if (isExchangeBroadcastCastAvailableProvider(path)) {
            R.string.exchange_cast_send
        } else {
            R.string.cast_to_chromecast
        }
        val label = binding.root.context.getString(labelRes)
        safeViews.btnCastCmd.contentDescription = label
        androidx.appcompat.widget.TooltipCompat.setTooltipText(safeViews.btnCastCmd, label)
    }

    private fun resolveActiveCommands(
        state: PlayerViewModel.PlayerState,
        canWrite: Boolean,
        canRead: Boolean,
        showRandomNavigation: Boolean,
    ): List<CommandPanelLayoutPlanner.PlayerCommand> {
        val commands = planner.buildActiveCommands(
            state,
            canWrite,
            canRead,
            isWifiConnected(binding.root.context),
            showFavorite = getLastKnownFavoriteVisible(),
            showRandom = showRandomNavigation,
            allowSeparateWindow = getLastKnownAllowSeparateWindow(),
            allowVrLaunch = getAllowVrLaunch(),
        )
        return if (isTvModeProvider()) planner.filterForTvMode(commands, state) else commands
    }

    private fun applyBigButtonsLayout(
        state: PlayerViewModel.PlayerState,
        canWrite: Boolean,
        canRead: Boolean,
        showSlideshow: Boolean,
        showRandomNavigation: Boolean,
    ) {
        binding.btnPlayPauseCmd.isVisible = shouldShowAnimatedPlayPause(state)
        binding.btnSlideshowCmd.isVisible = showSlideshow
        val activeCommands = resolveActiveCommands(state, canWrite, canRead, showRandomNavigation)
        val editLabel = CommandPanelLayoutPlanner.PlayerCommand.editTitleResFor(state.currentFile?.type)
        safeViews.btnEditCmd.contentDescription = binding.root.context.getString(editLabel)
        updateBigButtonsTopPanelContentDescriptions(editLabel)
        val totalSlots = resolveBigButtonsTopPanelSlotCount()
        val commandSlots = (totalSlots - bigButtonsFixedButtons().count { it.isVisible }).coerceAtLeast(0)
        val result = planner.planBigButtonsLayout(activeCommands, commandSlots)
        setLatestBigButtonsBarCommands(result.barCommands)
        setLatestOverflowCommands(result.overflowCommands)
        getOverflowableButtons().forEach { it.isVisible = false }
        result.barCommands.forEach { cmd -> barViewForCommand(cmd)?.isVisible = true }
        // S0293 (ADR-2): pin "Open in new window" inline in big-buttons mode (planner may keep it in overflow due to priority 610; inline override wins).
        // S0631: not part of the stream control set - keep it hidden for a live video stream.
        safeViews.btnOpenInSeparateWindowCmd.isVisible =
            getLastKnownAllowSeparateWindow() && !state.isLiveVideoStream
        safeViews.btnOverflowMenu.isVisible = result.showOverflowButton
    }

    private fun applyPortraitLayout(
        state: PlayerViewModel.PlayerState,
        canWrite: Boolean,
        canRead: Boolean,
        showSlideshow: Boolean,
        showRandomNavigation: Boolean,
    ) {
        setLatestBigButtonsBarCommands(emptyList())
        binding.btnPlayPauseCmd.isVisible = shouldShowAnimatedPlayPause(state)
        binding.btnSlideshowCmd.isVisible = showSlideshow
        val activeCommands = resolveActiveCommands(state, canWrite, canRead, showRandomNavigation)
        val availablePx = resolveAvailableCenterWidthPx()
        val resources = binding.root.resources
        val buttonPx = resources.getDimensionPixelSize(R.dimen.player_cmd_button_size)
        val overflowPx = resources.getDimensionPixelSize(R.dimen.player_cmd_overflow_width)
        val result = planner.planLayout(activeCommands, availablePx, buttonPx, overflowPx)
        setLatestOverflowCommands(result.overflowCommands)
        getOverflowableButtons().forEach { it.isVisible = false }
        result.barCommands.forEach { cmd -> barViewForCommand(cmd)?.isVisible = true }
        // S0631: not part of the stream control set - keep it hidden for a live video stream.
        safeViews.btnOpenInSeparateWindowCmd.isVisible =
            getLastKnownAllowSeparateWindow() && !state.isLiveVideoStream
        safeViews.btnOverflowMenu.isVisible = result.showOverflowButton
    }

    private fun applyLandscapeLayout(
        state: PlayerViewModel.PlayerState,
        canWrite: Boolean,
        canRead: Boolean,
        kinds: LandscapeMediaKinds,
        showRandomNavigation: Boolean,
        currentFile: com.sza.fastmediasorter.domain.model.MediaFile,
    ) {
        setLatestBigButtonsBarCommands(emptyList())

        // S0631: a live video stream routes the whole pass to the stream profile - it hides the
        // non-stream control set and re-enables only the owner-approved subset so portrait and
        // landscape show the same controls (criterion §11.5).
        if (state.isLiveVideoStream) {
            applyLandscapeStreamLayout(state, canWrite, canRead, showRandomNavigation)
            return
        }

        val isTvMode = isTvModeProvider()
        applyLandscapeTopButtons(state, canWrite, kinds, showRandomNavigation, currentFile)
        applyLandscapeMediaActionButtons(state, canWrite, kinds, currentFile, isTvMode)
        applyLandscapeDocumentButtons(kinds, canWrite)
        applyLandscapeImageButtons(state, kinds, canWrite, currentFile, isTvMode)

        // S0129: overflow-only commands (barCapable=false) exposed in landscape via ⋯ button.
        val landscapeOverflowCmds = resolveActiveCommands(state, canWrite, canRead, showRandomNavigation)
            .filter { !it.barCapable }
        setLatestOverflowCommands(landscapeOverflowCmds)
        safeViews.btnOverflowMenu.isVisible = landscapeOverflowCmds.isNotEmpty()
    }

    /**
     * S0631: live video stream profile. Hide the entire non-stream control set, then re-enable only
     * the owner-approved subset so portrait and landscape show the same controls (criterion §11.5).
     * SEND_TO is overflow-only (barCapable=false) and surfaces via the ⋯ button as the share-link entry.
     */
    private fun applyLandscapeStreamLayout(
        state: PlayerViewModel.PlayerState,
        canWrite: Boolean,
        canRead: Boolean,
        showRandomNavigation: Boolean,
    ) {
        getOverflowableButtons().forEach { it.isVisible = false }
        binding.btnPlayPauseCmd.isVisible = false
        binding.btnSlideshowCmd.isVisible = false
        binding.btnInfoCmd.isVisible = true
        binding.btnFullscreenCmd.isVisible = true
        safeViews.btnSaveFrameCmd.isVisible = true
        safeViews.btnEditCmd.isVisible = true
        safeViews.btnEditCmd.contentDescription = binding.root.context.getString(R.string.control)
        safeViews.btnRotationToggleCmd.isVisible = state.showRotationToggle
        val exchangeCast = state.currentFile?.path?.let(isExchangeBroadcastCastAvailableProvider) == true
        safeViews.btnCastCmd.isVisible = exchangeCast || (
            mediaCapabilities.supportsCast &&
                (getCastMediaManager()?.isCastAvailable == true) &&
                isWifiConnected(binding.root.context)
            )
        val streamOverflowCmds = planner.buildActiveCommands(
            state,
            canWrite,
            canRead,
            isWifiConnected(binding.root.context),
            showFavorite = getLastKnownFavoriteVisible(),
            showRandom = showRandomNavigation,
            allowSeparateWindow = getLastKnownAllowSeparateWindow(),
            allowVrLaunch = getAllowVrLaunch(),
        ).filter { !it.barCapable }
        setLatestOverflowCommands(streamOverflowCmds)
        safeViews.btnOverflowMenu.isVisible = streamOverflowCmds.isNotEmpty()
    }

    private fun applyLandscapeTopButtons(
        state: PlayerViewModel.PlayerState,
        canWrite: Boolean,
        kinds: LandscapeMediaKinds,
        showRandomNavigation: Boolean,
        currentFile: com.sza.fastmediasorter.domain.model.MediaFile,
    ) {
        binding.btnRandomCmd.isVisible = showRandomNavigation
        binding.btnDeleteCmd.isVisible = canWrite && state.allowDelete
        binding.btnFavorite.isVisible = getLastKnownFavoriteVisible()
        // S0459: the ad-hoc Share bar button is gone - outbound is the unified «Send to..» (SEND_TO) overflow command.
        binding.btnShareCmd.isVisible = false
        binding.btnInfoCmd.isVisible = true
        // S0301 Phase 05: the embedded Office viewer is a read-only document surface, so it gets
        // the same fullscreen affordance as PDF/EPUB. Edit stays hidden (see btnEditCmd below).
        val isOffice = currentFile.type == MediaType.OFFICE_DOCUMENT
        binding.btnFullscreenCmd.isVisible =
            !kinds.isAudio &&
            (kinds.isImage || kinds.isVideo || kinds.isPdf || kinds.isText || kinds.isEpub || isOffice)
        binding.btnPlayPauseCmd.isVisible = shouldShowAnimatedPlayPause(state)
        binding.btnSlideshowCmd.isVisible = kinds.isImage || kinds.isVideo
        binding.btnBlackScreenCmd.isVisible = (kinds.isAudio || kinds.isVideo) && state.showBlackScreenButton
    }

    private fun applyLandscapeMediaActionButtons(
        state: PlayerViewModel.PlayerState,
        canWrite: Boolean,
        kinds: LandscapeMediaKinds,
        currentFile: com.sza.fastmediasorter.domain.model.MediaFile,
        isTvMode: Boolean,
    ) {
        safeViews.btnRenameCmd.isVisible = canWrite && state.allowRename
        safeViews.btnUndoCmd.isVisible = state.lastOperation != null && canWrite
        safeViews.btnLyricsCmd.isVisible = kinds.isVideo && currentFile.type == MediaType.AUDIO
        safeViews.btnSearchYoutubeMusicCmd.isVisible = kinds.isVideo && currentFile.type == MediaType.AUDIO
        safeViews.btnCastCmd.isVisible =
            mediaCapabilities.supportsCast &&
            (getCastMediaManager()?.isCastAvailable == true) &&
            (kinds.isImage || kinds.isVideo) &&
            isWifiConnected(binding.root.context)
        safeViews.btnEditCmd.isVisible =
            (kinds.isImage && canWrite && !isTvMode) || (kinds.isVideo && !kinds.isAudio) || kinds.isPdf
        safeViews.btnSaveFrameCmd.isVisible = currentFile.type == MediaType.VIDEO
        safeViews.btnEditCmd.contentDescription = binding.root.context.getString(
            CommandPanelLayoutPlanner.PlayerCommand.editTitleResFor(currentFile.type)
        )
    }

    private fun applyLandscapeDocumentButtons(
        kinds: LandscapeMediaKinds,
        canWrite: Boolean,
    ) {
        safeViews.btnGoogleLensPdfCmd.isVisible = kinds.isPdf
        safeViews.btnOcrPdfCmd.isVisible = kinds.isPdf
        safeViews.btnTranslatePdfCmd.isVisible = kinds.isPdf
        safeViews.btnSearchPdfCmd.isVisible = kinds.isPdf
        safeViews.btnPdfThumbnailsCmd.isVisible = kinds.isPdf
        safeViews.btnCopyTextCmd.isVisible = kinds.isText || kinds.isPdf
        safeViews.btnEditTextCmd.isVisible = kinds.isText && canWrite
        safeViews.btnTranslateTextCmd.isVisible = kinds.isText
        safeViews.btnTextSettingsCmd.isVisible = kinds.isText
        safeViews.btnSearchTextCmd.isVisible = kinds.isText
        safeViews.btnSearchEpubCmd.isVisible = kinds.isEpub
        safeViews.btnTranslateEpubCmd.isVisible = kinds.isEpub
        safeViews.btnEpubTextSettingsCmd.isVisible = kinds.isEpub
        safeViews.btnOcrEpubCmd.isVisible = kinds.isEpub
        safeViews.btnPdfTextSettingsCmd.isVisible = kinds.isPdf
    }

    private fun applyLandscapeImageButtons(
        state: PlayerViewModel.PlayerState,
        kinds: LandscapeMediaKinds,
        canWrite: Boolean,
        currentFile: com.sza.fastmediasorter.domain.model.MediaFile,
        isTvMode: Boolean,
    ) {
        // S0459: image Google Lens is now a unified-menu receiver, not a panel button - kept hidden here.
        safeViews.btnGoogleLensImageCmd.isVisible = false
        if (kinds.isImage) {
            safeViews.btnTranslateImageCmd.isVisible = state.enableTranslation
            safeViews.btnOcrImageCmd.isVisible = state.enableOcr
            safeViews.btnImageTextSettingsCmd.isVisible = state.enableOcr || state.enableTranslation
        } else {
            safeViews.btnTranslateImageCmd.isVisible = false
            safeViews.btnImageTextSettingsCmd.isVisible = false
            safeViews.btnOcrImageCmd.isVisible = false
        }
        // S0459: Print is now a «Send to..» receiver (settings-gated), not a panel button - kept hidden here.
        safeViews.btnPrintCmd.isVisible = false
        val isStaticBitmap = kinds.isImage &&
            !currentFile.name.lowercase().endsWith(".gif") &&
            !currentFile.name.lowercase().endsWith(".apng")
        safeViews.btnOpenInSeparateWindowCmd.isVisible = getLastKnownAllowSeparateWindow()
        safeViews.btnCropCmd.isVisible = isStaticBitmap && canWrite && !kinds.isReadOnly && !isTvMode
        safeViews.btnCropToFileCmd.isVisible = isStaticBitmap && !isTvMode
        safeViews.btnCompressCopyCmd.isVisible = isStaticBitmap && !isTvMode
        safeViews.btnDrawOverlayCmd.isVisible = isStaticBitmap && !isTvMode
    }

    private fun shouldShowAnimatedPlayPause(state: PlayerViewModel.PlayerState): Boolean {
        val type = state.currentFile?.type
        val isImage = type == MediaType.IMAGE || type == MediaType.GIF
        return isImage && isAnimatedContentProvider() && !state.isLiveVideoStream
    }

    private companion object {
        const val ENABLED_ALPHA = 1f
        const val DISABLED_ALPHA = 0.5f
    }
}

/**
 * S3790: the media-kind flags of [CommandPanelAvailabilityUpdater.applyLandscapeLayout] travel as
 * one value so the call site cannot transpose adjacent booleans.
 */
private data class LandscapeMediaKinds(
    val isReadOnly: Boolean,
    val isImage: Boolean,
    val isVideo: Boolean,
    val isPdf: Boolean,
    val isText: Boolean,
    val isEpub: Boolean,
    val isAudio: Boolean,
)
