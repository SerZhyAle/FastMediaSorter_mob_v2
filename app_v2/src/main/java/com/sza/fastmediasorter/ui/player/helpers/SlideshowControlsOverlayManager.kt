package com.sza.fastmediasorter.ui.player.helpers

import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewStub
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.PlayerSlideshowControlsContentBinding
import com.sza.fastmediasorter.ui.player.PlayerActivity
import com.sza.fastmediasorter.ui.player.PlayerViewModel
import com.sza.fastmediasorter.utils.UserActionLogger

/**
 * Visible controls and state badge for a running photo slideshow.
 *
 * Inflated from `slideshowControlsStub` only on the first photo show. The row auto-hides after the
 * player panel delay but never while paused; the badge stays while the show is active so the user can
 * always tell that a show runs. Video and audio have their own transport controls and never get it.
 */
class SlideshowControlsOverlayManager(
    private val activity: PlayerActivity,
    private val viewModel: PlayerViewModel,
) {
    private var controls: PlayerSlideshowControlsContentBinding? = null
    private var inflatedFrom: ViewStub? = null
    private val hideHandler = Handler(Looper.getMainLooper())
    private val hideRow = Runnable { controls?.slideshowControlsRow?.isVisible = false }
    private var lastShowActive = false

    fun render(state: PlayerViewModel.PlayerState) {
        val showActive = state.isPhotoSlideshowActive
        val bound = if (showActive) ensureInflated() else currentBinding()
        if (bound == null) {
            lastShowActive = showActive
            return
        }
        if (!showActive) {
            hideHandler.removeCallbacks(hideRow)
            bound.slideshowControlsRow.isVisible = false
            bound.ivSlideshowState.isVisible = false
            lastShowActive = false
            return
        }
        val paused = state.isPaused
        bound.btnSlideshowPauseResume.setIconResource(if (paused) R.drawable.ic_play else R.drawable.ic_pause)
        bound.btnSlideshowPauseResume.contentDescription =
            activity.getString(if (paused) R.string.slideshow_resume else R.string.slideshow_pause)
        bound.ivSlideshowState.setImageResource(if (paused) R.drawable.ic_pause else R.drawable.ic_slideshow)
        bound.ivSlideshowState.contentDescription =
            activity.getString(if (paused) R.string.slideshow_status_paused else R.string.slideshow_status_running)
        bound.ivSlideshowState.isVisible = true
        if (!lastShowActive || paused) reveal() else scheduleHide()
        lastShowActive = true
    }

    /** Shows the row and restarts its auto-hide; a no-op outside a photo show. */
    fun reveal() {
        if (!viewModel.state.value.isPhotoSlideshowActive) return
        val bound = ensureInflated() ?: return
        bound.slideshowControlsRow.isVisible = true
        scheduleHide()
    }

    private fun scheduleHide() {
        hideHandler.removeCallbacks(hideRow)
        if (viewModel.state.value.isPaused) return
        val delayMs = viewModel.settings.value.playerPanelAutoHideSeconds
            .coerceIn(MIN_HIDE_SECONDS, MAX_HIDE_SECONDS) * MILLIS_PER_SECOND
        hideHandler.postDelayed(hideRow, delayMs)
    }

    // The activity can rebind its layout (rotation), so controls inflated from an older layout's stub are dropped.
    // This manager is the only one that inflates the stub, so the stub it inflated identifies the live layout.
    private fun currentBinding(): PlayerSlideshowControlsContentBinding? {
        if (inflatedFrom !== activity.activityBinding.slideshowControlsStub) {
            controls = null
            inflatedFrom = null
        }
        return controls
    }

    private fun ensureInflated(): PlayerSlideshowControlsContentBinding? {
        val stub = activity.activityBinding.slideshowControlsStub
        // A stub with no parent has been inflated already and cannot be inflated twice.
        if (currentBinding() == null && stub.parent != null) {
            controls = bindAndWire(stub.inflate())
            inflatedFrom = stub
        }
        return controls
    }

    private fun bindAndWire(root: View): PlayerSlideshowControlsContentBinding {
        val bound = PlayerSlideshowControlsContentBinding.bind(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val safe = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.updatePadding(left = safe.left, top = safe.top, right = safe.right, bottom = safe.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(root)
        bound.btnSlideshowPrev.setOnClickListener {
            UserActionLogger.logButtonClick("SlideshowPrev", "PlayerActivity")
            activity.navigationManager.navigatePreviousFromControl()
            reveal()
        }
        bound.btnSlideshowNext.setOnClickListener {
            UserActionLogger.logButtonClick("SlideshowNext", "PlayerActivity")
            activity.navigationManager.navigateNextFromControl()
            reveal()
        }
        bound.btnSlideshowPauseResume.setOnClickListener {
            UserActionLogger.logButtonClick("SlideshowPauseResume", "PlayerActivity")
            activity.photoSlideshowControlManager.togglePause()
            reveal()
        }
        bound.btnSlideshowStop.setOnClickListener {
            UserActionLogger.logButtonClick("SlideshowStop", "PlayerActivity")
            activity.photoSlideshowControlManager.stop()
        }
        bound.btnSlideshowSettings.setOnClickListener {
            UserActionLogger.logButtonClick("SlideshowSettings", "PlayerActivity")
            activity.controlsSetupManager.showSlideshowSettingsDialog()
        }
        return bound
    }

    fun release() {
        hideHandler.removeCallbacks(hideRow)
    }

    private companion object {
        const val MIN_HIDE_SECONDS = 1
        const val MAX_HIDE_SECONDS = 600
        const val MILLIS_PER_SECOND = 1000L
    }
}
