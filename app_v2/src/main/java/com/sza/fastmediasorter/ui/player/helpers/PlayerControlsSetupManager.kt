package com.sza.fastmediasorter.ui.player.helpers

import android.content.res.Configuration
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.lifecycle.LifecycleCoroutineScope
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.util.errorUnlessCancellation
import com.sza.fastmediasorter.databinding.ActivityPlayerUnifiedBinding
import com.sza.fastmediasorter.ui.player.PlayerActivity
import com.sza.fastmediasorter.ui.player.PlayerViewModel
import com.sza.fastmediasorter.ui.player.SlideshowController
import com.sza.fastmediasorter.ui.player.SlideshowSettingsDialogFragment
import com.sza.fastmediasorter.utils.UserActionLogger
import com.sza.fastmediasorter.utils.applyTopSystemBarInsetMargin
import com.sza.fastmediasorter.utils.getStatusBarHeightSafe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Manages setup of all controls in PlayerActivity.
 *
 * Consolidates button click listeners and delegates to appropriate managers:
 * - Navigation controls (previous/next)
 * - Playback controls (play/pause, volume)
 * - Slideshow controls
 * - Document controls (PDF, EPUB navigation)
 * - Translation controls
 * - Text viewer controls
 * - Search controls
 *
 * Extracted from PlayerActivity to reduce size and improve organization.
 */
class PlayerControlsSetupManager(
    private val activity: PlayerActivity,
    private val binding: ActivityPlayerUnifiedBinding,
    private val viewModel: PlayerViewModel,
    private val lifecycleScope: LifecycleCoroutineScope,
    private val slideshowController: SlideshowController,
    private val pdfViewerManagerProvider: () -> PdfViewerManager,
    private val epubViewerManagerProvider: () -> EpubViewerManager,
    private val textViewerManagerProvider: () -> TextViewerManager,
    private val translationManager: TranslationManager,
    private val translationButtonManager: TranslationButtonManager,
    private val exoPlayerControlsManager: ExoPlayerControlsManager,
    private val searchControlsManager: SearchControlsManager,
    private val blackScreenOverlayManager: BlackScreenOverlayManager,
    private val bigButtonsMode: Boolean = false
) {
    private val safeViews = PlayerBindingSafeViews(binding)
    private val bigButtonsModeManager = PlayerBigButtonsModeManager(activity)

    /**
     * Setup all controls in the activity.
     * Called once from onCreate.
     */
    fun setupAllControls() {
        setupNavigationControls()
        setupPlaybackControls()
        setupSlideshowControls()
        setupCommandButtons()
        setupPdfControls()
        setupEpubControls()
        setupTranslationControls()
        setupLyricsViewerControls()
        setupTextViewerControls()
        setupSearchControls()
        setupDocumentFullscreenExitButton()
        setupExoPlayerControls()
        applyBigButtonsModeToPlaybackRow()
    }

    /**
     * S0158: Expand ExoPlayer controls button row to full-width 2× height when big buttons mode
     * is active. Targets [R.id.exoPlayerButtonRow] inside the PlayerView - the visible playback
     * controls in both portrait and landscape non-fullscreen mode.
     */
    fun applyBigButtonsModeToPlaybackRow() {
        if (!bigButtonsMode) return
        val exoRow = binding.playerView.findViewById<LinearLayout>(R.id.exoPlayerButtonRow)
            ?: return
        exoRow.post {
            bigButtonsModeManager.applyToBottomPlaybackRow(exoRow, bigButtonsMode = true)
        }
    }

    /**
     * Setup navigation controls (Previous/Next buttons).
     */
    private fun setupNavigationControls() {
        binding.btnPrevious.setOnClickListener {
            UserActionLogger.logButtonClick("Previous", "PlayerActivity")
            activity.navigationManager.navigatePreviousFromButton()
        }

        binding.btnNext.setOnClickListener {
            UserActionLogger.logButtonClick("Next", "PlayerActivity")
            activity.navigationManager.navigateNextFromButton()
        }
    }

    /**
     * Setup playback controls (Play/Pause, Volume).
     */
    private fun setupPlaybackControls() {
        binding.btnPlayPauseCmd.setOnClickListener {
            UserActionLogger.logButtonClick("PlayPauseCmd", "PlayerActivity")
            toggleAnimatedPlaybackControl()
        }

        binding.btnPlayPause.setOnClickListener {
            UserActionLogger.logButtonClick("PlayPause", "PlayerActivity")

            if (activity.isCurrentAnimatedContent() && toggleAnimatedPlaybackControl()) {
                activity.scheduleHideControls()
                return@setOnClickListener
            }

            viewModel.togglePause()

            if (viewModel.state.value.isPaused) {
                slideshowController.pauseSlideshow()
            } else {
                slideshowController.resumeSlideshow()
            }

            activity.updatePlayPauseButton()
            activity.scheduleHideControls()
        }

        // Volume controls for audio files
        binding.btnVolumeDown.setOnClickListener {
            UserActionLogger.logButtonClick("VolumeDown", "PlayerActivity")
            activity.adjustVolume(-0.2f)
            activity.scheduleHideControls()
        }

        binding.btnVolumeUp.setOnClickListener {
            UserActionLogger.logButtonClick("VolumeUp", "PlayerActivity")
            activity.adjustVolume(0.2f)
            activity.scheduleHideControls()
        }
    }

    // Keep the command bar / controls visible when pausing an animation so the user can tap Play to resume.
    private fun toggleAnimatedPlaybackControl(): Boolean {
        val paused = if (activity.isCurrentAnimatedContent()) activity.toggleAnimatedPlayback() else null
        if (paused == null) return false
        viewModel.setPaused(paused)
        if (paused) {
            slideshowController.pauseSlideshow()
        } else {
            slideshowController.resumeSlideshow()
        }
        activity.updatePlayPauseButton()
        return true
    }

    /**
     * Setup slideshow controls.
     */
    private fun setupSlideshowControls() {
        binding.btnSlideShow.setOnClickListener {
            UserActionLogger.logButtonClick("SlideShow", "PlayerActivity")
            activity.photoSlideshowControlManager.toggle()
            activity.scheduleHideControls()
        }

        binding.btnSlideShow.setOnLongClickListener {
            UserActionLogger.logButtonClick("SlideShowLong", "PlayerActivity")
            showSlideshowSettingsDialog()
            activity.scheduleHideControls()
            true
        }

        // The command-panel button is the only slideshow control a photo viewer always shows, so its
        // long press is the settings opener before a show starts.
        binding.btnSlideshowCmd.setOnLongClickListener {
            UserActionLogger.logButtonClick("SlideShowCmdLong", "PlayerActivity")
            showSlideshowSettingsDialog()
            true
        }
    }

    fun showSlideshowSettingsDialog() {
        val fm = activity.supportFragmentManager
        if (fm.findFragmentByTag(SLIDESHOW_SETTINGS_TAG) != null || fm.isStateSaved) return
        SlideshowSettingsDialogFragment().show(fm, SLIDESHOW_SETTINGS_TAG)
    }

    /**
     * Setup command panel buttons (Info, Lyrics, Favorite, Delete).
     */
    private fun setupCommandButtons() {
        binding.btnInfoCmd.setOnClickListener {
            UserActionLogger.logButtonClick("InfoCmd", "PlayerActivity")
            activity.showFileInfo()
            activity.scheduleHideControls()
        }

        binding.btnLyricsCmd.setOnClickListener {
            UserActionLogger.logButtonClick("LyricsCmd", "PlayerActivity")
            activity.searchAndShowLyrics()
            activity.scheduleHideControls()
        }

        binding.btnSearchYoutubeMusicCmd?.setOnClickListener {
            UserActionLogger.logButtonClick("SearchYoutubeMusicCmd", "PlayerActivity")
            activity.searchInYoutubeMusic()
            activity.scheduleHideControls()
        }

        binding.root.findViewById<android.widget.ImageButton>(
            com.sza.fastmediasorter.R.id.btnCastCmd
        )?.setOnClickListener {
            UserActionLogger.logButtonClick("CastCmd", "PlayerActivity")
            activity.castCurrentMedia()
            activity.scheduleHideControls()
        }

        binding.btnFavorite.setOnClickListener {
            UserActionLogger.logButtonClick("Favorite", "PlayerActivity")
            viewModel.toggleFavorite()
            activity.scheduleHideControls()
        }

        binding.btnDelete.setOnClickListener {
            UserActionLogger.logButtonClick("Delete", "PlayerActivity")
            activity.fileOperationsHandler.deleteCurrentFile()
            activity.scheduleHideControls()
        }

        binding.btnBlackScreenCmd?.setOnClickListener {
            UserActionLogger.logButtonClick("BlackScreenCmd", "PlayerActivity")
            blackScreenOverlayManager.show()
        }
    }

    /**
     * Setup PDF viewer controls (page navigation, zoom).
     */
    private fun setupPdfControls() {
        binding.btnPdfPrevPage.setOnClickListener {
            UserActionLogger.logButtonClick("PdfPrevPage", "PlayerActivity")
            pdfViewerManagerProvider().showPreviousPage()
            activity.scheduleHideControls()
        }

        binding.btnPdfHome.setOnClickListener {
            UserActionLogger.logButtonClick("PdfHome", "PlayerActivity")
            pdfViewerManagerProvider().showFirstPage()
            activity.scheduleHideControls()
        }

        binding.btnPdfEnd?.setOnClickListener {
            UserActionLogger.logButtonClick("PdfEnd", "PlayerActivity")
            pdfViewerManagerProvider().showLastPage()
            activity.scheduleHideControls()
        }

        binding.btnPdfNextPage.setOnClickListener {
            UserActionLogger.logButtonClick("PdfNextPage", "PlayerActivity")
            pdfViewerManagerProvider().showNextPage()
            activity.scheduleHideControls()
        }

        binding.btnPdfZoomIn.setOnClickListener {
            UserActionLogger.logButtonClick("PdfZoomIn", "PlayerActivity")
            zoomPhotoViewByButton(zoomIn = true)
        }

        binding.btnPdfZoomOut.setOnClickListener {
            UserActionLogger.logButtonClick("PdfZoomOut", "PlayerActivity")
            zoomPhotoViewByButton(zoomIn = false)
        }

        // PDF Translation Button (in command panel)
        binding.btnTranslatePdfCmd.setOnClickListener {
            UserActionLogger.logButtonClick("TranslatePdfCmd", "PlayerActivity")
            pdfViewerManagerProvider().toggleTranslation()
            activity.scheduleHideControls()
        }
        binding.btnTranslatePdfCmd.setOnLongClickListener {
            Timber.d("PlayerActivity: btnTranslatePdfCmd long-clicked")
            translationButtonManager.showTranslationSettingsDialog()
            true
        }
    }

    /**
     * The photoView zoom buttons serve PDF pages and still images: PDF keeps its additive 0.5 step,
     * a still image steps multiplicatively by 1.25 (MEDIA-VIEWER rule 3.1).
     */
    private fun zoomPhotoViewByButton(zoomIn: Boolean) {
        val photoView = binding.photoView
        val isPdfPage = viewModel.state.value.currentFile?.type == com.sza.fastmediasorter.domain.model.MediaType.PDF
        if (isPdfPage && pdfViewerManagerProvider().isInScrollMode()) {
            // The PhotoView is hidden in PDF scroll mode; the page list owns the zoom there.
            pdfViewerManagerProvider().stepPdfZoom(zoomIn)
            return
        }
        val newScale = when {
            isPdfPage && zoomIn -> (photoView.scale + 0.5f).coerceAtMost(photoView.maximumScale)
            isPdfPage -> (photoView.scale - 0.5f).coerceAtLeast(photoView.minimumScale)
            zoomIn -> ViewerZoomMath.stepIn(photoView.scale, photoView.maximumScale)
            else -> ViewerZoomMath.stepOut(photoView.scale, photoView.minimumScale)
        }
        if (newScale != photoView.scale) {
            photoView.setScale(newScale, true)
        }
    }

    /**
     * Setup EPUB viewer controls (chapter navigation, TOC, font size).
     */
    private fun setupEpubControls() {
        binding.btnEpubPrevChapter.setOnClickListener {
            UserActionLogger.logButtonClick("EpubPrevChapter", "PlayerActivity")
            epubViewerManagerProvider().showPreviousChapter()
            activity.scheduleHideControls()
        }

        binding.btnEpubHome.setOnClickListener {
            UserActionLogger.logButtonClick("EpubHome", "PlayerActivity")
            epubViewerManagerProvider().showFirstChapter()
            activity.scheduleHideControls()
        }

        binding.btnEpubNextChapter.setOnClickListener {
            UserActionLogger.logButtonClick("EpubNextChapter", "PlayerActivity")
            epubViewerManagerProvider().showNextChapter()
            activity.scheduleHideControls()
        }

        binding.btnEpubToc.setOnClickListener {
            UserActionLogger.logButtonClick("EpubToc", "PlayerActivity")
            epubViewerManagerProvider().showTableOfContents()
            activity.scheduleHideControls()
        }

        binding.btnEpubFontSizeDecrease.setOnClickListener {
            UserActionLogger.logButtonClick("EpubFontSizeDecrease", "PlayerActivity")
            epubViewerManagerProvider().decreaseFontSizeStep()
            activity.scheduleHideControls()
        }

        binding.btnEpubFontSizeIncrease.setOnClickListener {
            UserActionLogger.logButtonClick("EpubFontSizeIncrease", "PlayerActivity")
            epubViewerManagerProvider().increaseFontSizeStep()
            activity.scheduleHideControls()
        }
    }

    /**
     * Setup translation controls (image, PDF, EPUB, text translation buttons).
     */
    private fun setupTranslationControls() {
        // S4977: on a device class the licence forbids, the toast installed by TranslationButtonManager
        // owns these clicks; a listener set here would replace it with a run that cannot succeed.
        val translationRunnable = translationButtonManager.canRunTranslation()

        // Image Translation Button (deprecated - kept for compatibility)
        if (translationRunnable) {
            safeViews.btnTranslateImage.setOnClickListener {
                UserActionLogger.logButtonClick("TranslateImage", "PlayerActivity (deprecated)")
                activity.translateCurrentImage()
                activity.scheduleHideControls()
            }
        }
        safeViews.btnTranslateImage.setOnLongClickListener {
            Timber.d("PlayerActivity: btnTranslateImage long-clicked (deprecated)")
            translationButtonManager.showTranslationSettingsDialog()
            true
        }

        // Image Translation Button (command panel)
        if (translationRunnable) {
            binding.btnTranslateImageCmd.setOnClickListener {
                UserActionLogger.logButtonClick("TranslateImageCmd", "PlayerActivity")
                activity.translateCurrentImage()
                activity.scheduleHideControls()
            }
        }
        binding.btnTranslateImageCmd.setOnLongClickListener {
            Timber.d("PlayerActivity: btnTranslateImageCmd long-clicked")
            translationButtonManager.showTranslationSettingsDialog()
            true
        }

        // Text Settings Buttons (all types) - show translation/OCR settings dialog
        binding.btnTextSettingsCmd.setOnClickListener {
            UserActionLogger.logButtonClick("TextSettingsCmd", "PlayerActivity")
            translationButtonManager.showTranslationSettingsDialog()
        }
        binding.btnPdfTextSettingsCmd.setOnClickListener {
            UserActionLogger.logButtonClick("PdfTextSettingsCmd", "PlayerActivity")
            translationButtonManager.showTranslationSettingsDialog()
        }
        // Thumbnail navigation button (landscape cmd panel) - same action as overflow menu_pdf_thumbnails
        binding.btnPdfThumbnailsCmd?.setOnClickListener {
            UserActionLogger.logButtonClick("PdfThumbnailsCmd", "PlayerActivity")
            if (activity._pdfViewerManager != null) activity.pdfViewerManager.showThumbnailNavigation()
        }
        binding.btnEpubTextSettingsCmd.setOnClickListener {
            UserActionLogger.logButtonClick("EpubTextSettingsCmd", "PlayerActivity")
            translationButtonManager.showTranslationSettingsDialog()
        }
        binding.btnImageTextSettingsCmd.setOnClickListener {
            UserActionLogger.logButtonClick("ImageTextSettingsCmd", "PlayerActivity")
            translationButtonManager.showTranslationSettingsDialog()
        }

        // Translation Font Size Controls
        binding.btnTranslationFontDecrease?.setOnClickListener {
            UserActionLogger.logButtonClick("TranslationFontDecrease", "PlayerActivity")
            binding.translationLensOverlay.decreaseFontSize()
            activity.scheduleHideControls()
        }

        binding.btnTranslationFontIncrease?.setOnClickListener {
            UserActionLogger.logButtonClick("TranslationFontIncrease", "PlayerActivity")
            binding.translationLensOverlay.increaseFontSize()
            activity.scheduleHideControls()
        }
    }

    /**
     * Setup lyrics viewer controls.
     */
    private fun setupLyricsViewerControls() {
        safeViews.btnCloseLyricsViewer.setOnClickListener {
            UserActionLogger.logButtonClick("CloseLyricsViewer", "PlayerActivity")
            activity.hideLyricsViewer()
            activity.scheduleHideControls()
        }

        safeViews.btnTranslateLyrics.setOnClickListener {
            UserActionLogger.logButtonClick("TranslateLyrics", "PlayerActivity")
            val currentText = safeViews.tvLyricsContent.text.toString()
            if (currentText.isBlank()) return@setOnClickListener

            Toast.makeText(activity, R.string.translation_started, Toast.LENGTH_SHORT).show()

            // Execute translation
            lifecycleScope.launch(Dispatchers.IO) {
                try {
                    // Translate to default target language (user's preferred language or Russian)
                    val targetLang = translationManager.getTargetLanguageCode()
                        ?: TranslationManager.languageCodeToMLKit("ru")

                    val translatedText = translationManager.translate(currentText, targetLang = targetLang)

                    withContext(Dispatchers.Main) {
                        if (translatedText != null) {
                            safeViews.tvLyricsContent.text = translatedText
                        } else {
                            Toast.makeText(activity, R.string.translation_error, Toast.LENGTH_SHORT).show()
                        }
                    }
                } catch (e: Exception) {
                    e.errorUnlessCancellation("Lyrics translation failed")
                    withContext(Dispatchers.Main) {
                        Toast.makeText(activity, R.string.translation_error, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        // Apply WindowInsets to lyricsViewerContainer so close/translate buttons don't hide
        // behind the status bar (top) or navigation bar (sides in landscape).
        // Mirrors the same insets handling used for topCommandPanel and bottomPanelsContainer.
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(safeViews.lyricsViewerContainer) { view, insets ->
            val statusBar = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.statusBars())
            val navBar = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.navigationBars())
            view.setPadding(navBar.left, statusBar.top, navBar.right, navBar.bottom)
            Timber.d(
                "LyricsContainer: Applied insets top=${statusBar.top} left=${navBar.left} " +
                    "right=${navBar.right} bottom=${navBar.bottom}"
            )
            insets
        }
        safeViews.lyricsViewerContainer.post {
            safeViews.lyricsViewerContainer.requestApplyInsets()
        }
    }

    /**
     * Setup text viewer controls.
     * Delegates to TextViewerManager.
     */
    private fun setupTextViewerControls() {
        textViewerManagerProvider().setupControls()
    }

    /**
     * Setup search controls.
     * Delegates to SearchControlsManager.
     */
    private fun setupSearchControls() {
        searchControlsManager.setupSearchControls()
    }

    /**
     * Setup ExoPlayer custom navigation buttons.
     * Delegates to ExoPlayerControlsManager.
     */
    private fun setupExoPlayerControls() {
        exoPlayerControlsManager.setupExoPlayerNavigationButtons()
    }

    /**
     * Setup fullscreen exit button.
     * S1115: this always-visible overlay button is shown in fullscreen mode for PDF/EPUB/TXT and
     * VIDEO; tapping it restores the command panel (exits fullscreen).
     */
    fun setupDocumentFullscreenExitButton() {
        // S4305: the button floats over the edge-to-edge media area, which starts at window y=0 once the
        // command panel (the only status-bar padding carrier) is hidden.
        safeViews.btnDocumentFullscreenExit.applyTopSystemBarInsetMargin(reserveHiddenSideBars = true)
        keepTextViewerCloseClearOfExitButton()
        safeViews.btnDocumentFullscreenExit.setOnClickListener {
            UserActionLogger.logButtonClick("DocumentFullscreenExit", "PlayerActivity")
            if (!viewModel.state.value.showCommandPanel) {
                viewModel.toggleCommandPanel()
            }
        }
    }

    /**
     * The text viewer's close button shares the top/end corner with the exit button:
     * it moves past that button and below the status bar.
     */
    private fun keepTextViewerCloseClearOfExitButton() {
        val exit = safeViews.btnDocumentFullscreenExit.layoutParams as android.view.ViewGroup.MarginLayoutParams
        val close = safeViews.btnCloseTextViewer
        val params = close.layoutParams as android.view.ViewGroup.MarginLayoutParams
        params.marginEnd += exit.marginEnd + exit.width
        close.layoutParams = params
        close.applyTopSystemBarInsetMargin(reserveHiddenSideBars = true)
    }

    /**
     * Update fullscreen exit button visibility.
     * S1115: shown in fullscreen mode for PDF/EPUB/TXT and VIDEO (video fullscreen otherwise offers
     * no visible way back to the command panel).
     * S2026: never in PiP - the small window has the system's own expand/close controls, and this
     * updater runs on every state change, so without the gate it re-shows what the PiP manager hid.
     */
    fun updateDocumentFullscreenExitButtonVisibility() {
        if (activity.isInPipModeNow()) {
            safeViews.btnDocumentFullscreenExit.visibility = android.view.View.GONE
            return
        }
        val currentFile = viewModel.state.value.currentFile
        val isFullscreen = !viewModel.state.value.showCommandPanel
        val isFullscreenExitEligible =
            currentFile?.type == com.sza.fastmediasorter.domain.model.MediaType.PDF ||
                currentFile?.type == com.sza.fastmediasorter.domain.model.MediaType.EPUB ||
                currentFile?.type == com.sza.fastmediasorter.domain.model.MediaType.TEXT ||
                currentFile?.type == com.sza.fastmediasorter.domain.model.MediaType.VIDEO

        val isVideo = currentFile?.type == com.sza.fastmediasorter.domain.model.MediaType.VIDEO
        val isVideoControllerVisible = binding.playerView.isControllerFullyVisible

        val shouldBeVisible = isFullscreen && isFullscreenExitEligible && (!isVideo || isVideoControllerVisible)
        safeViews.btnDocumentFullscreenExit.visibility =
            if (shouldBeVisible) android.view.View.VISIBLE else android.view.View.GONE
    }

    /**
     * Setup toolbar with navigation, WindowInsets for status bar / nav bar overlap avoidance,
     * and bottom panels container insets.
     * Extracted from PlayerActivity.setupToolbar().
     */
    fun setupToolbar() {
        binding.toolbar.setNavigationOnClickListener {
            Timber.d("PlayerActivity: toolbar navigation (back) clicked")
            activity.onBackPressedDispatcher.onBackPressed()
        }

        // Apply WindowInsets to toolbar to avoid overlap with status bar
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(binding.toolbar) { view, insets ->
            val statusBarTop = insets.getStatusBarHeightSafe(view.resources)
            val cutoutTop = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.displayCutout()).top
            val topPadding = maxOf(statusBarTop, cutoutTop)
            view.setPadding(
                view.paddingLeft,
                topPadding,
                view.paddingRight,
                view.paddingBottom
            )
            Timber.d("Toolbar: Applied status bar insets - top=$topPadding")
            insets
        }

        // Apply WindowInsets to topCommandPanel.
        // Use statusBars | captionBar | displayCutout with getStatusBarHeightSafe fallback for OEM
        // Android 8 car screens
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(binding.topCommandPanel) { view, insets ->
            val statusBarTop = insets.getStatusBarHeightSafe(view.resources)
            val captionTop = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.captionBar()).top
            val cutoutTop = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.displayCutout()).top
            val topPadding = maxOf(statusBarTop, captionTop, cutoutTop)

            val navBarInsets = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.navigationBars())
            val cutoutInsets = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.displayCutout())
            val leftPadding = maxOf(navBarInsets.left, cutoutInsets.left)
            val rightPadding = maxOf(navBarInsets.right, cutoutInsets.right)

            view.setPadding(
                leftPadding,
                topPadding,
                rightPadding,
                view.paddingBottom
            )
            insets
        }

        // Force insets application after View is attached to window
        binding.topCommandPanel.post {
            binding.topCommandPanel.requestApplyInsets()
            Timber.d("TopCommandPanel: Requested apply insets in setupToolbar() [posted]")
        }

        setupTopEndOverlayInsets()
        setupMiniNowPlayingInsets()

        // Apply WindowInsets to bottomPanelsContainer
        safeViews.bottomPanelsContainer.let { container ->
            androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(container) { view, insets ->
                val systemBarsInsets = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars())
                view.setPadding(
                    systemBarsInsets.left,
                    view.paddingTop,
                    systemBarsInsets.right,
                    systemBarsInsets.bottom
                )
                Timber.d(
                    "BottomPanelsContainer: Applied system bar insets - " +
                        "left=${systemBarsInsets.left}, right=${systemBarsInsets.right}, " +
                        "bottom=${systemBarsInsets.bottom}"
                )
                insets
            }
        }
    }

    private fun setupTopEndOverlayInsets() {
        keepInTopEndSafeArea(safeViews.tvCountdown)
        keepInTopEndSafeArea(binding.vinylIndicator)
        keepInTopEndSafeArea(binding.sleepTimerBadge)
    }

    /**
     * Keeps a top-end corner overlay clear of system bars and display cutouts. The top inset counts
     * only while topCommandPanel is hidden, because a visible panel already sits above the overlay.
     */
    private fun keepInTopEndSafeArea(overlay: View) {
        val declared = overlay.layoutParams as? ViewGroup.MarginLayoutParams ?: return
        val baseTop = declared.topMargin
        val baseEnd = declared.marginEnd
        ViewCompat.setOnApplyWindowInsetsListener(overlay) { view, insets ->
            val topInset = if (binding.topCommandPanel.isVisible) {
                0
            } else {
                val statusTop = insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.statusBars()).top
                val cutoutTop = insets.getInsets(WindowInsetsCompat.Type.displayCutout()).top
                maxOf(statusTop, cutoutTop)
            }
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            val endInset = if (view.layoutDirection == View.LAYOUT_DIRECTION_RTL) {
                maxOf(systemBars.left, cutout.left)
            } else {
                maxOf(systemBars.right, cutout.right)
            }
            val params = view.layoutParams as? ViewGroup.MarginLayoutParams
            if (params != null) {
                val targetTop = baseTop + topInset
                val targetEnd = baseEnd + endInset
                if (params.topMargin != targetTop || params.marginEnd != targetEnd) {
                    params.topMargin = targetTop
                    params.marginEnd = targetEnd
                    view.layoutParams = params
                }
            }
            insets
        }
        overlay.post { ViewCompat.requestApplyInsets(overlay) }
    }

    private fun setupMiniNowPlayingInsets() {
        // Keep the floating landscape pill clear of side system bars and display cutouts.
        if (activity.resources.configuration.orientation != Configuration.ORIENTATION_LANDSCAPE) return
        val barRoot = binding.miniNowPlayingBar.root
        val baseMargin = activity.resources.getDimensionPixelSize(
            R.dimen.mini_now_playing_landscape_margin
        )
        ViewCompat.setOnApplyWindowInsetsListener(barRoot) { view, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            val leftInset = maxOf(systemBars.left, cutout.left)
            val rightInset = maxOf(systemBars.right, cutout.right)
            val isRtl = view.layoutDirection == View.LAYOUT_DIRECTION_RTL
            val targetStart = baseMargin + if (isRtl) rightInset else leftInset
            val targetEnd = baseMargin + if (isRtl) leftInset else rightInset
            val params = view.layoutParams as? ViewGroup.MarginLayoutParams
            if (params != null && (params.marginStart != targetStart || params.marginEnd != targetEnd)) {
                params.marginStart = targetStart
                params.marginEnd = targetEnd
                view.layoutParams = params
            }
            insets
        }
        barRoot.post { ViewCompat.requestApplyInsets(barRoot) }
    }

    private companion object {
        const val SLIDESHOW_SETTINGS_TAG = "SlideshowSettingsDialogFragment"
    }
}
