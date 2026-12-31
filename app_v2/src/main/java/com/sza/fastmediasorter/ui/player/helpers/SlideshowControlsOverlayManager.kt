package com.sza.fastmediasorter.ui.player.helpers

import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.ViewStub
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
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
    private var lastBottomInsetPx = 0
    private var lastCutoutExtraBottomPx = 0
    private val rowLayoutChangeListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        syncBackgroundMusicTrackPosition()
    }
    private val hideHandler = Handler(Looper.getMainLooper())
    private val hideRow = Runnable {
        val bound = controls ?: return@Runnable
        bound.slideshowControlsRow.isVisible = false
        val state = viewModel.state.value
        bound.ivSlideshowState.isVisible =
            state.isPhotoSlideshowActive && !state.showCommandPanel && !state.isPaused
        syncBackgroundMusicTrackPosition()
    }
    private var lastShowActive = false

    fun render(state: PlayerViewModel.PlayerState) {
        // Hide the bottom fullscreen slideshow overlay while the command panel is open so it does not
        // overlap Copy/Move panels; topCommandPanel already exposes slideshow state and stop control.
        val showActive = state.isPhotoSlideshowActive && !state.showCommandPanel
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
            syncBackgroundMusicTrackPosition()
            return
        }
        val paused = state.isPaused
        bound.btnSlideshowPauseResume.setIconResource(if (paused) R.drawable.ic_play else R.drawable.ic_pause)
        bound.btnSlideshowPauseResume.contentDescription =
            activity.getString(if (paused) R.string.slideshow_resume else R.string.slideshow_pause)
        val statusText = activity.getString(
            if (paused) R.string.slideshow_status_paused else R.string.slideshow_status_running
        )
        ViewCompat.setStateDescription(bound.slideshowControlsRow, statusText)
        bound.ivSlideshowState.setImageResource(R.drawable.ic_slideshow)
        bound.ivSlideshowState.contentDescription = activity.getString(R.string.slideshow_status_running)
        if (!lastShowActive || paused) {
            reveal()
        } else {
            bound.ivSlideshowState.isVisible = !bound.slideshowControlsRow.isVisible
            scheduleHide()
        }
        lastShowActive = true
    }

    /** Shows the row and restarts its auto-hide; a no-op outside a fullscreen photo show. */
    fun reveal() {
        val state = viewModel.state.value
        if (!state.isPhotoSlideshowActive || state.showCommandPanel) return
        val bound = ensureInflated() ?: return
        bound.slideshowControlsRow.isVisible = true
        // Never show the corner indicator alongside the control pill; it reads as a conflicting button.
        bound.ivSlideshowState.isVisible = false
        syncBackgroundMusicTrackPosition()
        scheduleHide()
    }

    /**
     * Keeps `tvBackgroundMusicTrack` above `slideshowControlsRow` while the control pill is visible.
     * `bottomPanelsContainer` already sits below the pill and reserves `systemBars.bottom` in both
     * orientations, so only extra bottom display cutout clearance is added when the row is hidden.
     */
    fun syncBackgroundMusicTrackPosition() {
        val trackView = activity.safeViews.tvBackgroundMusicTrack
        val resources = activity.resources
        val baseMargin = resources.getDimensionPixelSize(
            R.dimen.activity_player_unified_tvBackgroundMusicTrack_layout_marginBottom
        )
        val bound = currentBinding()
        val row = bound?.slideshowControlsRow
        val targetBottomMargin = if (row != null && row.isVisible) {
            val gapPx = resources.getDimensionPixelSize(R.dimen.player_epub_button_margin_top)
            val root = bound.slideshowControlsRoot
            val clearancePx = if (root.height > 0 && row.height > 0 && row.top > 0) {
                (root.height - row.top) + gapPx
            } else {
                val fallbackHeight = resources.getDimensionPixelSize(R.dimen.token_touch_target_min)
                val rowBottomMargin = (row.layoutParams as? ViewGroup.MarginLayoutParams)?.bottomMargin ?: 0
                lastBottomInsetPx + rowBottomMargin + fallbackHeight + gapPx
            }
            maxOf(baseMargin + lastCutoutExtraBottomPx, clearancePx)
        } else {
            baseMargin + lastCutoutExtraBottomPx
        }
        val params = trackView.layoutParams as? ViewGroup.MarginLayoutParams ?: return
        if (params.bottomMargin != targetBottomMargin) {
            trackView.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                bottomMargin = targetBottomMargin
            }
        }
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
            detachBindingListeners()
            controls = null
            inflatedFrom = null
            lastBottomInsetPx = 0
            lastCutoutExtraBottomPx = 0
        }
        return controls
    }

    private fun detachBindingListeners() {
        controls?.slideshowControlsRow?.removeOnLayoutChangeListener(rowLayoutChangeListener)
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
            val systemBottom = insets.getInsets(WindowInsetsCompat.Type.systemBars()).bottom
            lastBottomInsetPx = safe.bottom
            // bottomPanelsContainer reserves systemBars.bottom below tvBackgroundMusicTrack in both
            // orientations; keep only extra displayCutout bottom clearance to avoid doubling it.
            val panelConsumed = if (activity.safeViews.bottomPanelsContainer.isVisible) systemBottom else 0
            lastCutoutExtraBottomPx = (safe.bottom - panelConsumed).coerceAtLeast(0)
            view.updatePadding(left = safe.left, top = safe.top, right = safe.right, bottom = safe.bottom)
            syncBackgroundMusicTrackPosition()
            insets
        }
        bound.slideshowControlsRow.addOnLayoutChangeListener(rowLayoutChangeListener)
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
        detachBindingListeners()
    }

    private companion object {
        const val MIN_HIDE_SECONDS = 1
        const val MAX_HIDE_SECONDS = 600
        const val MILLIS_PER_SECOND = 1000L
    }
}
