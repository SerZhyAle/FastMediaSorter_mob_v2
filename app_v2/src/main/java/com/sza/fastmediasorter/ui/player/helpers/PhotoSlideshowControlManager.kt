package com.sza.fastmediasorter.ui.player.helpers

import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.ui.player.PlayerActivity
import com.sza.fastmediasorter.ui.player.PlayerViewModel

/**
 * The single entry point for starting, stopping and pausing the slideshow.
 *
 * The show lives in two places - the view model flag (which drives music and panel visibility) and
 * the [com.sza.fastmediasorter.ui.player.SlideshowController] timer. Every trigger (touch zone,
 * on-screen button, command panel, keyboard) goes through here so the two never drift apart: a zone
 * that flipped the flag twice used to leave the timer stopped while the music kept playing.
 */
class PhotoSlideshowControlManager(
    private val activity: PlayerActivity,
    private val viewModel: PlayerViewModel,
) {
    // Set only when the settings dialog paused a running show, so closing it never resumes a show the
    // user had paused themselves.
    private var pausedByDialog = false

    val isActive: Boolean get() = viewModel.state.value.isSlideShowActive

    fun toggle() {
        if (isActive) stop() else start()
    }

    fun start() {
        if (isActive) return
        viewModel.setSlideShowActive(true)
        val state = viewModel.state.value
        if (state.skipVideosInSlideshow && state.currentFile?.type == MediaType.VIDEO) {
            viewModel.nextFile(skipDocuments = true)
        }
        activity.showSlideshowEnabledMessage()
        syncTimerAndButtons()
    }

    fun stop() {
        if (!isActive) return
        val wasPhotoShow = viewModel.state.value.isPhotoSlideshowActive
        viewModel.setSlideShowActive(false)
        // A pause left behind would open the next video paused; video/audio keep their own pause state.
        if (wasPhotoShow && viewModel.state.value.isPaused) viewModel.setPaused(false)
        pausedByDialog = false
        syncTimerAndButtons()
    }

    fun togglePause() {
        val state = viewModel.state.value
        if (!state.isPhotoSlideshowActive) return
        pausedByDialog = false
        setShowPaused(!state.isPaused)
    }

    fun pauseForDialog() {
        val state = viewModel.state.value
        if (state.isPhotoSlideshowActive && !state.isPaused) {
            pausedByDialog = true
            setShowPaused(true)
        }
    }

    fun resumeAfterDialog() {
        if (!pausedByDialog) return
        pausedByDialog = false
        if (viewModel.state.value.isPhotoSlideshowActive && viewModel.state.value.isPaused) setShowPaused(false)
    }

    private fun setShowPaused(paused: Boolean) {
        viewModel.setPaused(paused)
        val controller = activity.slideshowController
        if (paused) {
            controller.pauseSlideshow()
        } else if (controller.isPaused()) {
            controller.resumeSlideshow()
        } else {
            activity.navigationManager.updateSlideshowState()
        }
        activity.updatePlayPauseButton()
    }

    private fun syncTimerAndButtons() {
        activity.dialogAndUiStateManager.updateSlideShowButton()
        activity.navigationManager.updateSlideshowState()
    }
}
