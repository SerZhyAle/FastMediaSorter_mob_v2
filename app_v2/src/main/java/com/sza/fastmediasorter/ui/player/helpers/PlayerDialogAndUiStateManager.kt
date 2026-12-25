package com.sza.fastmediasorter.ui.player.helpers

import android.view.Gravity
import android.view.Menu
import android.view.View
import android.widget.Toast
import androidx.appcompat.widget.PopupMenu
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.lifecycle.LifecycleCoroutineScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.util.errorUnlessCancellation
import com.sza.fastmediasorter.databinding.ActivityPlayerUnifiedBinding
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.ResourceProfile
import com.sza.fastmediasorter.ui.common.popupIconColor
import com.sza.fastmediasorter.ui.dialog.DialogKeyboardDelegate
import com.sza.fastmediasorter.ui.dialog.ResourcePickerDialog
import com.sza.fastmediasorter.ui.player.CommandPanelController
import com.sza.fastmediasorter.ui.player.DestinationButtonsManager
import com.sza.fastmediasorter.ui.player.PlayerActivity
import com.sza.fastmediasorter.ui.player.PlayerDialogHelper
import com.sza.fastmediasorter.ui.player.PlayerViewModel
import com.sza.fastmediasorter.ui.player.state.PlayerImageEditMode
import com.sza.fastmediasorter.util.showBoundTo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.util.Locale

/**
 * Manager for dialog operations and UI state coordination in PlayerActivity.
 * 
 * Centralizes:
 * - Dialog display with business logic validation (read-only checks, file existence)
 * - Panel visibility management (command panel, copy/move panels, controls)
 * - Volume and audio touch zones visibility coordination
 * - Integration with PlayerDialogHelper for actual dialog implementation
 * 
 * Implements coordinator pattern to reduce PlayerActivity complexity.
 */
@android.annotation.SuppressLint("SetTextI18n")
class PlayerDialogAndUiStateManager(
    private val activity: PlayerActivity,
    private val viewModel: PlayerViewModel,
    private val binding: ActivityPlayerUnifiedBinding,
    private val dialogHelper: PlayerDialogHelper,
    private val destinationButtonsManager: DestinationButtonsManager,
    private val commandPanelController: CommandPanelController,
    private val textViewerManagerProvider: () -> TextViewerManager,
    private val mediaLoaderManager: PlayerMediaLoaderManager,
    private val networkFileManager: NetworkFileManager,
    private val imageLoadingManager: com.sza.fastmediasorter.ui.player.ImageLoadingManager,
    private val lifecycleScope: LifecycleCoroutineScope
) {
    private val safeViews = PlayerBindingSafeViews(binding)
    private val compactElementsManager = PlayerCompactElementsManager(binding)

    /**
     * Auto-hide manager for tvFileNameOverlay.
     * Wired externally after construction (depends on viewModel lambda).
     */
    var filenameOverlayManager: FilenameOverlayAutoHideManager? = null

    /**
     * Flag indicating audio slideshow photo mode is active.
     * When true, audio files should NOT force command panel / system bars visible.
     */
    var isAudioSlideshowPhotoMode: Boolean = false

    /**
     * Reference to AudioSlideshowPhotoModeManager, set after both managers are initialized.
     * Required for updateBackgroundMusicTrackDisplay() delegation.
     */
    var audioSlideshowPhotoModeManager: AudioSlideshowPhotoModeManager? = null

    // ========================================
    // S0213 Pillar A / Pillar C - Snackbars
    // ========================================

    /**
     * S0213 Pillar A: show a snackbar telling the user the just-played file is in decoder cooldown.
     * Manual single-file context only - the slideshow / playlist path auto-skips before getting here.
     * The action button delegates to the supplied [onSkip] (typically `viewModel.nextFile`).
     */
    fun showDecoderCooldownSnackbar(remainingSec: Int, onSkip: () -> Unit) {
        val message = activity.getString(R.string.s0213_decoder_cooldown_manual, remainingSec)
        Snackbar.make(binding.root, message, Snackbar.LENGTH_LONG)
            .setAction(R.string.s0213_action_skip) { onSkip() }
            .show()
        Timber.i("cooldown snackbar shown: remainingSec=$remainingSec")
    }

    /**
     * S0213 Pillar C: one-shot snackbar shown when MemoryEnduranceTracker emits verdict=FAIL or
     * drift_from_baseline ≥ 50 %. Length INDEFINITE so the user must explicitly act. The "Close
     * player" action delegates to [onClosePlayer] (typically `activity.finish()`).
     */
    fun showMemoryDegradationSnackbar(onClosePlayer: () -> Unit) {
        Snackbar.make(binding.root, R.string.s0213_memory_alert_message, Snackbar.LENGTH_INDEFINITE)
            .setAction(R.string.s0213_memory_alert_action) { onClosePlayer() }
            .show()
        Timber.i("memory degradation snackbar shown")
    }

    // ========================================
    // Dialog Operations with Business Logic
    // ========================================
    
    /**
     * Show rename dialog with read-only validation.
     * Checks if current resource is read-only and shows error toast if so.
     */
    fun showRenameDialog() {
        Timber.d("PlayerDialogAndUiStateManager: showRenameDialog()")
        
        val resource = viewModel.state.value.resource
        if (resource?.isReadOnly == true) {
            Toast.makeText(activity, activity.getString(R.string.error_read_only), Toast.LENGTH_SHORT).show()
            return
        }
        
        val currentFile = viewModel.state.value.currentFile
        if (currentFile == null) {
            Toast.makeText(activity, activity.getString(R.string.msg_no_file_to_edit), Toast.LENGTH_SHORT).show()
            return
        }
        
        dialogHelper.showRenameDialog(currentFile)
    }
    
    /**
     * Show image edit dialog with read-only and file validation.
     * Handles IMAGE and GIF types.
     */
    fun showImageEditDialog() {
        Timber.d("PlayerDialogAndUiStateManager: showImageEditDialog()")
        
        // Check for Read-only mode
        val resource = viewModel.state.value.resource
        if (resource?.isReadOnly == true) {
            Toast.makeText(activity, activity.getString(R.string.error_read_only), Toast.LENGTH_SHORT).show()
            return
        }
        
        val currentFile = viewModel.state.value.currentFile
        if (currentFile == null) {
            Toast.makeText(activity, activity.getString(R.string.msg_no_file_to_edit), Toast.LENGTH_SHORT).show()
            return
        }
        
        dialogHelper.showImageEditDialog(currentFile)
    }
    
    /**
     * Show GIF edit dialog with file validation.
     * Allows speed adjustment and frame extraction.
     */
    fun showGifEditDialog() {
        Timber.d("PlayerDialogAndUiStateManager: showGifEditDialog()")
        
        val currentFile = viewModel.state.value.currentFile
        if (currentFile == null) {
            Toast.makeText(activity, activity.getString(R.string.msg_no_file_to_edit), Toast.LENGTH_SHORT).show()
            return
        }
        
        dialogHelper.showGifEditDialog(currentFile)
    }
    
    /**
     * Show PDF edit dialog with export options.
     * Creates AlertDialog with available PDF operations.
     */
    fun showPdfEditDialog() {
        Timber.d("PlayerDialogAndUiStateManager: showPdfEditDialog()")
        
        val pageCount = activity.pdfViewerManager.pdfPageCount
        val options = buildList {
            add(activity.getString(R.string.pdf_export_to_jpg))
            if (pageCount > 1) add(activity.getString(R.string.pdf_export_selected_to_jpg))
        }.toTypedArray()

        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.pdf_edit_title)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> exportPdfToJpg()
                    1 -> PdfPageSelectionDialog.show(
                        activity = activity,
                        currentPageIndex = activity.pdfViewerManager.currentPageIndex(),
                        pageCount = pageCount,
                        onSelected = ::exportPdfToJpg,
                    )
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .create()
        DialogKeyboardDelegate.applyTo(dialog) {}
        dialog.showBoundTo(activity)
    }
    
    /**
     * Export PDF pages to JPG images.
     * Handles network file download and conversion.
     */
    private fun exportPdfToJpg(pageIndexes: List<Int>? = null) {
        Timber.d("PlayerDialogAndUiStateManager: exportPdfToJpg()")
        
        val currentFile = viewModel.state.value.currentFile ?: return
        
        lifecycleScope.launch {
            activity.loadingIndicatorCoordinator.show(LoadingSource.PDF_EXPORT)
            Toast.makeText(activity, R.string.pdf_exporting_started, Toast.LENGTH_SHORT).show()
            
            try {
                // Determine file to export
                val fileToExport = withContext(Dispatchers.IO) {
                    if (currentFile.path.contains("://")) {
                        // Network file - ensure it's cached/downloaded
                        networkFileManager.prepareFileForRead(currentFile)
                    } else {
                        File(currentFile.path)
                    }
                }
                
                val result = com.sza.fastmediasorter.utils.PdfExportHelper.exportPdfPagesToJpg(
                    activity,
                    fileToExport,
                    pageIndexes
                )
                
                withContext(Dispatchers.Main) {
                    result.onSuccess { count ->
                        Toast.makeText(
                            activity,
                            activity.getString(R.string.pdf_export_success, count),
                            Toast.LENGTH_LONG
                        ).show()
                    }.onFailure { e ->
                        Toast.makeText(
                            activity,
                            activity.getString(
                                R.string.pdf_export_failed,
                                activity.getString(R.string.friendly_copy_error_generic)
                            ),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
                
            } catch (e: Exception) {
                e.errorUnlessCancellation("PDF export failed")
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        activity,
                        activity.getString(
                            R.string.pdf_export_failed,
                            activity.getString(R.string.friendly_copy_error_generic)
                        ),
                        Toast.LENGTH_LONG
                    ).show()
                }
            } finally {
                withContext(Dispatchers.Main) {
                    activity.loadingIndicatorCoordinator.hide(LoadingSource.PDF_EXPORT)
                }
            }
        }
    }

    /**
     * Show copy dialog with file validation.
     */
    fun showCopyDialog() {
        Timber.d("PlayerDialogAndUiStateManager: showCopyDialog()")
        
        val currentFile = viewModel.state.value.currentFile ?: return
        val resourceId = activity.intent.getLongExtra("resourceId", -1)
        dialogHelper.showCopyDialog(currentFile, resourceId)
    }
    
    /**
     * Show move dialog with read-only validation.
     */
    fun showMoveDialog() {
        Timber.d("PlayerDialogAndUiStateManager: showMoveDialog()")
        
        val resource = viewModel.state.value.resource
        if (resource?.isReadOnly == true) {
            Toast.makeText(activity, activity.getString(R.string.error_read_only), Toast.LENGTH_SHORT).show()
            return
        }
        
        val currentFile = viewModel.state.value.currentFile ?: return
        val resourceId = activity.intent.getLongExtra("resourceId", -1)
        dialogHelper.showMoveDialog(currentFile, resourceId)
    }
    
    // ========================================
    // UI State Management
    // ========================================
    
    /**
     * Update panel visibility based on command panel mode.
     * Coordinates visibility of:
     * - Top command panel and filename overlay
     * - Copy/Move panels
     * - Touch zones overlays
     * - Controls overlay
     * - Small controls application
     * 
     * IMPORTANT: For AUDIO files, command panel is ALWAYS visible (ignores showCommandPanel flag).
     * Audio playback requires persistent access to Previous/Next/Favorite commands.
     */
    fun updatePanelVisibility(showCommandPanel: Boolean) {
        val state = viewModel.state.value
        val isAudioFile = state.currentFile?.type == MediaType.AUDIO

        // OVERRIDE: Audio files ALWAYS show command panel (except in audio slideshow photo mode)
        val forceShowPanel = showCommandPanel || (isAudioFile && !isAudioSlideshowPhotoMode)

        // Starting a photo slideshow already enters fullscreen (showCommandPanel = false); an
        // explicitly opened panel (showCommandPanel == true) renders without stopping slideshow music.
        // An edit overlay owns the screen: a later state change must not bring the panel back over it.
        val editOverlayActive = state.imageEditMode != PlayerImageEditMode.NONE

        val chromeHidden = isCommandChromeHidden(state)
        val inPipMode = activity.isInPipModeNow()

        val showPanel = !inPipMode && forceShowPanel && !editOverlayActive && !chromeHidden
        Timber.d(
            "updatePanelVisibility(show=%s, pip=%s, audio=%s, slideshow=%s, edit=%s, hidden=%s) -> %s",
            showCommandPanel,
            inPipMode,
            isAudioFile,
            state.isPhotoSlideshowActive,
            editOverlayActive,
            chromeHidden,
            showPanel,
        )

        if (showPanel) {
            // Command panel mode
            binding.topCommandPanel.isVisible = true
            // Filename overlay visibility in command-panel mode is managed by
            // FilenameOverlayAutoHideManager. Notify it to restore its logical state.
            // In audio slideshow photo mode the overlay must stay hidden.
            if (isAudioSlideshowPhotoMode) {
                binding.tvFileNameOverlay.isVisible = false
            } else {
                filenameOverlayManager?.onEnterCommandPanelMode()
                    // Fallback when manager is not yet wired (early init calls)
                    ?: run { binding.tvFileNameOverlay.isVisible = true }
            }

            // Restore default top margin from resources. topCommandPanel is outside the FrameLayout
            // containing tvFileNameOverlay, so adding panel.height here shifts the filename too low.
            binding.tvFileNameOverlay.let { overlay ->
                val lp = overlay.layoutParams as? android.widget.FrameLayout.LayoutParams
                if (lp != null) {
                    lp.topMargin = activity.resources.getDimensionPixelSize(
                        R.dimen.activity_player_unified_tvFileNameOverlay_layout_marginTop
                    )
                    overlay.layoutParams = lp
                }
            }
            
            // DEBUG: Log actual view state after setting
            binding.topCommandPanel.post {
                Timber.d("PlayerDialogAndUiStateManager: topCommandPanel ACTUAL state - visibility=${binding.topCommandPanel.visibility}, " +
                    "width=${binding.topCommandPanel.width}, height=${binding.topCommandPanel.height}, " +
                    "x=${binding.topCommandPanel.x}, y=${binding.topCommandPanel.y}, " +
                    "alpha=${binding.topCommandPanel.alpha}, parent=${binding.topCommandPanel.parent?.javaClass?.simpleName}")
            }
            
            // Touch zones visibility will be managed by displayImage() based on loadFullSizeImages setting
            // (standard 2-zone overlay vs 3-zone overlay with gesture area)
            // Copy/Move panel visibility is controlled by updateCommandAvailability()
            binding.controlsOverlay.isVisible = false
            
            // Populate destination buttons (handles state restoration internally)
            activity.populateDestinationButtons()
            
            // Apply small controls setting if enabled (or global compact mode)
            if (state.showSmallControls || state.useCompactElements) {
                applySmallControlsIfNeeded(compactElementsMode = state.useCompactElements)
            } else {
                restoreCommandButtonHeightsIfNeeded()
            }

            // Apply global compact scaling to text and overlays
            if (state.useCompactElements) compactElementsManager.apply() else compactElementsManager.restore()
            
            // CRITICAL FIX: Show ExoPlayer controller when exiting fullscreen (Video/Audio)
            binding.playerView.showController()
        } else {
            // Fullscreen mode or slideshow mode
            binding.topCommandPanel.isVisible = false
            // Notify manager so it cancels the pending timer and remembers logical state.
            // Then hide the view (manager.onEnterFullscreenMode() does not touch isVisible
            // to stay compatible with audio-slideshow-photo mode paths).
            filenameOverlayManager?.onEnterFullscreenMode()
                ?: run { binding.tvFileNameOverlay.isVisible = false }
            // View-based overlays always hidden - TouchZoneGestureManager handles zones
            safeViews.touchZones3Overlay.isVisible = false
            safeViews.touchZonesOverlay.isVisible = false
            safeViews.copyToPanel.isVisible = false
            safeViews.moveToPanel.isVisible = false
            // controlsOverlay visibility is controlled in updateUI based on showControls
            
            // CRITICAL FIX: Hide ExoPlayer controller when entering fullscreen (Video/Audio)
            // The controller will reappear on touch due to ExoPlayer's built-in behavior
            binding.playerView.hideController()
            
            if (!state.showSmallControls) {
                restoreCommandButtonHeightsIfNeeded()
            }
        }
        
        // CRITICAL: Re-evaluate image scale type when panel visibility changes
        // This ensures the image immediately scales up/down when entering/exiting fullscreen
        imageLoadingManager.reEvaluateScaleTypeOnRotation()
        
        // Update audio touch zones overlay whenever panel visibility changes
        updateAudioTouchZonesVisibility()
        
        // Update text viewer close button visibility (User request: hide when command panel visible)
        textViewerManagerProvider().updateCloseButtonVisibility(forceShowPanel)
        ViewCompat.requestApplyInsets(safeViews.tvCountdown)
    }
    
    // The centre-tap toggle exists only in the image viewer; video and audio keep their panel.
    private fun isCommandChromeHidden(state: PlayerViewModel.PlayerState): Boolean {
        val type = state.currentFile?.type
        return state.commandChromeHidden && (type == MediaType.IMAGE || type == MediaType.GIF)
    }

    /**
     * Apply small controls sizing to command buttons.
     */
    private fun applySmallControlsIfNeeded(compactElementsMode: Boolean) {
        commandPanelController.applySmallControlsIfNeeded(compactElementsMode)
    }
    
    /**
     * Restore normal command button heights.
     */
    private fun restoreCommandButtonHeightsIfNeeded() {
        commandPanelController.restoreCommandButtonHeightsIfNeeded()
    }
    
    /**
     * Toggle Copy to panel collapsed/expanded state.
     */
    fun toggleCopyPanel() {
        Timber.d("PlayerDialogAndUiStateManager: toggleCopyPanel()")
        destinationButtonsManager.toggleCopyPanel()
    }

    /** Digit shortcut: move the current file to global destination slot [slot] (MEDIA-VIEWER rule 4.2). */
    fun triggerMoveSlot(slot: Int): Boolean = destinationButtonsManager.moveToSlot(slot)

    /** Shift+digit shortcut: copy the current file to global destination slot [slot]. */
    fun triggerCopySlot(slot: Int): Boolean = destinationButtonsManager.copyToSlot(slot)

    fun setCopyPanelExpanded(expanded: Boolean) {
        Timber.d("PlayerDialogAndUiStateManager: setCopyPanelExpanded(expanded=$expanded)")
        destinationButtonsManager.setCopyPanelExpanded(expanded)
    }
    
    /**
     * Toggle Move to panel collapsed/expanded state with read-only check.
     */
    fun toggleMovePanel() {
        Timber.d("PlayerDialogAndUiStateManager: toggleMovePanel()")
        
        val resource = viewModel.state.value.resource
        if (resource?.isReadOnly == true) {
            return
        }
        destinationButtonsManager.toggleMovePanel()
    }

    fun setMovePanelExpanded(expanded: Boolean) {
        Timber.d("PlayerDialogAndUiStateManager: setMovePanelExpanded(expanded=$expanded)")

        val resource = viewModel.state.value.resource
        if (resource?.isReadOnly == true) {
            return
        }
        destinationButtonsManager.setMovePanelExpanded(expanded)
    }
    
    /**
     * Update volume buttons visibility - show for audio and video files.
     * Delegates to PlayerMediaLoaderManager.
     */
    fun updateVolumeButtonsVisibility() {
        mediaLoaderManager.updateVolumeButtonsVisibility()
    }
    
    /**
     * Update audio touch zones overlay visibility based on:
     * - Current file is audio
     * - Fullscreen mode (not showing command panel or controls overlay)
     * - Touch zones are enabled
     * 
     * Delegates to PlayerMediaLoaderManager.
     */
    fun updateAudioTouchZonesVisibility() {
        mediaLoaderManager.updateAudioTouchZonesVisibility()
    }

    // ========================================
    // Slideshow / Countdown / Music UI State
    // ========================================

    /**
     * Update slideshow button appearance based on active state.
     * Alpha + color reflect whether slideshow is running.
     * Also forwards state to commandPanelController button.
     * Extracted from PlayerActivity.updateSlideShowButton().
     */
    fun updateSlideShowButton() {
        val isActive = viewModel.state.value.isSlideShowActive
        Timber.d("updateSlideShowButton: START - isActive=$isActive")
        binding.btnSlideShow.alpha = if (isActive) 1.0f else 0.5f
        if (isActive) {
            binding.btnSlideShow.setTextColor(android.content.res.ColorStateList.valueOf(android.graphics.Color.RED))
            binding.btnSlideShow.backgroundTintList = android.content.res.ColorStateList.valueOf(android.graphics.Color.parseColor("#33FF0000"))
        } else {
            binding.btnSlideShow.setTextColor(android.content.res.ColorStateList.valueOf(android.graphics.Color.WHITE))
            binding.btnSlideShow.backgroundTintList = android.content.res.ColorStateList.valueOf(android.graphics.Color.TRANSPARENT)
        }
        commandPanelController.updateSlideshowButtonColor(isActive)
        Timber.d("updateSlideShowButton: END")
    }

    /**
     * Update countdown display for slideshow (called by NavigationManager).
     * Hides countdown in audio slideshow photo mode.
     * Extracted from PlayerActivity.updateCountdownDisplay().
     */
    fun updateCountdownDisplay(seconds: Int) {
        if (activity.isFinishing || activity.isDestroyed) {
            Timber.d("updateCountdownDisplay: Activity finishing/destroyed, skipping UI update")
            return
        }

        if (isAudioSlideshowPhotoMode) {
            safeViews.tvCountdown.isVisible = false
            return
        }

        // Media library resources: countdown suppressed (advance via playback end)
        val profile = viewModel.state.value.resource?.profile
        if (profile == ResourceProfile.AUDIO_LIBRARY || profile == ResourceProfile.VIDEO_LIBRARY) {
            safeViews.tvCountdown.isVisible = false
            return
        }

        // Mixed resource with playToEnd: suppress countdown for audio/video files
        val currentFile = viewModel.state.value.currentFile
        if (viewModel.state.value.playToEndInSlideshow &&
            (currentFile?.type == MediaType.AUDIO || currentFile?.type == MediaType.VIDEO)) {
            safeViews.tvCountdown.isVisible = false
            return
        }

        safeViews.tvCountdown.text = "$seconds.."
        safeViews.tvCountdown.isVisible = true
        if (seconds == 0) {
            safeViews.tvCountdown.isVisible = false
        } else {
            ViewCompat.requestApplyInsets(safeViews.tvCountdown)
        }
    }

    /**
     * Update background music track name display.
     * Shows track name in bottom-left corner during slideshow with music.
     * In audio slideshow photo mode, delegates to audioSlideshowPhotoModeManager.
     * Extracted from PlayerActivity.updateBackgroundMusicTrackDisplay().
     *
     * @param trackName track name without extension, or null to hide
     */
    fun updateBackgroundMusicTrackDisplay(trackName: String?) {
        if (activity.isFinishing || activity.isDestroyed) {
            return
        }

        if (isAudioSlideshowPhotoMode) {
            audioSlideshowPhotoModeManager?.updateCurrentSongLabel()
            return
        }

        val isPaused = activity.backgroundMusicManager.isMusicPausedByUser
        val formatted = BackgroundMusicTrackFormatter.formatTrackLabel(trackName, isPaused)
        if (formatted.isNotEmpty()) {
            safeViews.tvBackgroundMusicTrack.text = formatted
            safeViews.tvBackgroundMusicTrack.isVisible = true
            activity.slideshowControlsOverlayManager.syncBackgroundMusicTrackPosition()
            Timber.d("BackgroundMusic: Showing track name: $formatted")
        } else {
            safeViews.tvBackgroundMusicTrack.isVisible = false
            Timber.d("BackgroundMusic: Hiding track name")
        }
    }

    /**
     * Compact popover anchored to the bottom-left background music pill with quick controls
     * (pause/resume music, next track, change source) that keep the slideshow running.
     */
    @android.annotation.SuppressLint("RestrictedApi")
    fun showBackgroundMusicPillMenu(anchor: View) {
        if (activity.isFinishing || activity.isDestroyed || isAudioSlideshowPhotoMode) return
        val isPaused = activity.backgroundMusicManager.isMusicPausedByUser
        val popup = PopupMenu(activity, anchor, Gravity.START)
        popup.setForceShowIcon(true)
        val iconColor = activity.popupIconColor()

        val pauseItem = popup.menu.add(
            Menu.NONE,
            MENU_MUSIC_PAUSE_RESUME,
            MENU_MUSIC_PAUSE_RESUME,
            if (isPaused) R.string.background_music_resume else R.string.background_music_pause,
        )
        pauseItem.icon = ContextCompat.getDrawable(
            activity,
            if (isPaused) R.drawable.ic_play else R.drawable.ic_pause,
        )?.mutate()?.apply { setTint(iconColor) }

        val nextItem = popup.menu.add(
            Menu.NONE,
            MENU_MUSIC_NEXT,
            MENU_MUSIC_NEXT,
            R.string.background_music_next_track,
        )
        nextItem.icon = ContextCompat.getDrawable(activity, R.drawable.ic_skip_next)
            ?.mutate()
            ?.apply { setTint(iconColor) }

        val sourceItem = popup.menu.add(
            Menu.NONE,
            MENU_MUSIC_CHANGE_SOURCE,
            MENU_MUSIC_CHANGE_SOURCE,
            R.string.background_music_change_source,
        )
        sourceItem.icon = ContextCompat.getDrawable(activity, R.drawable.ic_folder)
            ?.mutate()
            ?.apply { setTint(iconColor) }

        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                MENU_MUSIC_PAUSE_RESUME -> {
                    activity.backgroundMusicManager.toggleMusicPause()
                    true
                }
                MENU_MUSIC_NEXT -> {
                    activity.backgroundMusicManager.skipToNextRandomTrack()
                    true
                }
                MENU_MUSIC_CHANGE_SOURCE -> {
                    showBackgroundMusicSourcePicker()
                    true
                }
                else -> false
            }
        }
        popup.show()
    }

    private fun showBackgroundMusicSourcePicker() {
        ResourcePickerDialog(
            context = activity,
            lifecycleOwner = activity,
            getResourcesUseCase = viewModel.getResourcesUseCase,
            currentSelection = viewModel.state.value.slideshowMusicResourceId,
            title = activity.getString(R.string.select_music_source),
            allowClear = true,
            filter = { it.supportsAudio() },
            onResourceSelected = { resource ->
                viewModel.setSlideshowMusicResourceId(resource?.id)
            },
        ).show()
    }

    /**
     * Show file-info dialog enriched with live ExoPlayer data (duration, dimensions).
     * ExoPlayer already parsed the container during streaming, so its values override
     * the potentially-empty fields from the network file listing.
     */
    fun showFileInfo() {
        val currentFile = viewModel.state.value.currentFile
        if (currentFile == null) {
            Toast.makeText(activity, activity.getString(R.string.file_info_unavailable), Toast.LENGTH_SHORT).show()
            return
        }
        val player = activity._videoPlayerManager?.getPlayer()
        val exoDuration = player?.duration?.takeIf { it > 0 }
        val exoWidth = player?.videoSize?.width?.takeIf { it > 0 }
        val exoHeight = player?.videoSize?.height?.takeIf { it > 0 }
        val enrichedFile = if (exoDuration != null || exoWidth != null) {
            currentFile.copy(
                duration = exoDuration ?: currentFile.duration,
                width = exoWidth ?: currentFile.width,
                height = exoHeight ?: currentFile.height
            )
        } else currentFile
        Timber.d("showFileInfo: exoDuration=$exoDuration, exoSize=${exoWidth}x${exoHeight}")
        dialogHelper.showFileInfo(enrichedFile)
    }

    /**
     * S1474: "about this channel" for the stream the player is showing.
     *
     * The running engine is handed to the window rather than a second connection being opened, so the
     * picture the user is watching is never disturbed - and it is only borrowed: nothing here prepares,
     * stops or releases it. A channel the list does not know still opens the window, with its address and
     * its measured values and without a stored part (owner ruling, 2026-08-07).
     */
    @androidx.media3.common.util.UnstableApi
    fun showStreamInfo() {
        val url = viewModel.state.value.currentFile?.path
        if (url.isNullOrBlank()) {
            Toast.makeText(activity, activity.getString(R.string.file_info_unavailable), Toast.LENGTH_SHORT).show()
            return
        }
        lifecycleScope.launch {
            val source = viewModel.streamSourceByUrl(url)
            val engine = activity._videoPlayerManager?.getPlayer()
            val outcome = source?.let { viewModel.streamPlayOutcome(it.id) }
            com.sza.fastmediasorter.ui.dialog.StreamInfoDialog(activity, source, url, engine, outcome).show()
        }
    }

    companion object {
        private const val MENU_MUSIC_PAUSE_RESUME = 1
        private const val MENU_MUSIC_NEXT = 2
        private const val MENU_MUSIC_CHANGE_SOURCE = 3

        /** Format [millis] as H:MM:SS (or M:SS when < 1 hour). Returns "N/A" for null/zero. */
        fun formatDuration(millis: Long?): String {
            if (millis == null || millis <= 0) return "N/A"
            val s = millis / 1000
            val m = s / 60
            val h = m / 60
            return if (h > 0) "%d:%02d:%02d".format(h, m % 60, s % 60)
            else "%d:%02d".format(m, s % 60)
        }
    }
}
