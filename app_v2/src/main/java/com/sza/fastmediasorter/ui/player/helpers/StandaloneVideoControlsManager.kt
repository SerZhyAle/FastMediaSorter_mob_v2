package com.sza.fastmediasorter.ui.player.helpers

import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import androidx.annotation.IdRes
import androidx.media3.ui.PlayerView
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.utils.applySystemBarInsetPadding
import timber.log.Timber

/**
 * Sets up the unified Control button in the ExoPlayer controller overlay for
 * StandalonePlayerActivity. Mirrors the main player by routing video settings
 * through a single tabbed dialog instead of split popup/actions.
 */
class StandaloneVideoControlsManager(
    private val playerView: PlayerView,
    commandPanel: ViewGroup? = null,
    private val callback: StandaloneVideoControlsCallback
) {
    private val videoChrome = commandPanel?.let { VideoChromeVisibilityManager(playerView, it) }

    fun release() = videoChrome?.release()

    interface StandaloneVideoControlsCallback {
        fun showPlaybackControlDialog()
        // S1114: launch VR-immersive for the current standalone video.
        fun onVrLaunchClicked()
        // S1114: true when VR entry is available now (XR device + 3D/VR master toggle).
        fun isVrEntryAvailable(): Boolean
        fun onControllerVisibilityChanged(visibility: Int) {}
    }

    // PlayerView inflates custom_player_controls dynamically via controller_layout_id, so no binding exists.
    private fun <T : View> findControl(@IdRes id: Int): T? = playerView.findViewById(id)

    fun setupVideoControls() {
        // Keep exo_position / exo_progress / exo_duration clear of landscape nav bar and cutout;
        // bottomPanelsContainer already reserves the bottom nav-bar inset.
        findControl<View>(R.id.exo_bottom_bar)?.applySystemBarInsetPadding(
            applyLeft = true,
            applyTop = false,
            applyRight = true,
            applyBottom = false,
            useStatusBarHeightFallback = false,
        )

        findControl<ImageButton>(R.id.btnPlaybackControl)?.apply {
            setOnClickListener {
                callback.showPlaybackControlDialog()
            }
            contentDescription = playerView.context.getString(R.string.control)
        }

        // S1114: VR entry from the transport row - the standalone host has no VR badge, so this is its
        // only VR entry point. Reachable in fullscreen video via the tap-shown controller.
        findControl<ImageButton>(R.id.btnVrLaunch)?.setOnClickListener {
            callback.onVrLaunchClicked()
        }
        playerView.setControllerVisibilityListener(
            PlayerView.ControllerVisibilityListener { visibility ->
                if (visibility == View.VISIBLE) updateVrEntryButtonVisibility()
                callback.onControllerVisibilityChanged(visibility)
            }
        )
        updateVrEntryButtonVisibility()

        Timber.d("StandaloneVideoControlsManager: video controls wired")
    }

    /** S1114: show the transport-row VR button only when VR entry is available now. */
    private fun updateVrEntryButtonVisibility() {
        val available = callback.isVrEntryAvailable()
        findControl<View>(R.id.btnVrLaunch)?.visibility =
            if (available) View.VISIBLE else View.GONE
    }

    fun updateTrackButtonsVisibility(hasMultipleAudio: Boolean, hasSubtitles: Boolean) {
        Timber.d("StandaloneVideoControlsManager: track buttons - audio=$hasMultipleAudio, subtitles=$hasSubtitles")
    }
}
