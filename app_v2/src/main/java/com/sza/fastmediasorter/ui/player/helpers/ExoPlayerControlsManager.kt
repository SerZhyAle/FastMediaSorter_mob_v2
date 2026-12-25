package com.sza.fastmediasorter.ui.player.helpers

import android.view.View
import android.widget.ImageButton
import androidx.annotation.IdRes
import androidx.media3.ui.PlayerView
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.ActivityPlayerUnifiedBinding
import com.sza.fastmediasorter.domain.model.PlaybackOrderMode
import com.sza.fastmediasorter.utils.UserActionLogger
import com.sza.fastmediasorter.utils.applyReservedSideBarPadding
import timber.log.Timber

/**
 * Manages ExoPlayer custom controls setup and state for PlayerActivity.
 *
 * Responsibilities:
 * - Setup custom navigation buttons (previous/next file)
 * - Setup playback-order button with icon updates
 * - Setup unified playback control button
 * - Setup rewind/forward buttons for audiobook mode
 * - Update the playback-order button from PlayerState
 *
 * Custom controls in ExoPlayer controller overlay:
 * - exo_prev_file: Navigate to previous file
 * - exo_next_file: Navigate to next file
 * - exo_repeat: Cycle playback order modes
 * - btnPlaybackControl: Open unified Control dialog
 * - btnRewind10: Seek backward 10 seconds (audiobook)
 * - btnForward30: Seek forward 30 seconds (audiobook)
 */
class ExoPlayerControlsManager(
    private val binding: ActivityPlayerUnifiedBinding,
    private val callback: ExoPlayerControlsCallback
) {
    init {
        VideoChromeVisibilityManager(binding.playerView, binding.topCommandPanel)
    }

    interface ExoPlayerControlsCallback {
        fun onPreviousFile()
        fun onNextFile()
        fun onPlaybackOrderClicked()
        fun getPlaybackOrderMode(): PlaybackOrderMode
        fun showPlaybackControlDialog()
        fun onSeekForward(seconds: Int)
        fun onSeekBackward(seconds: Int)

        // S0641: true while a live video stream plays - drives the trimmed on-player control set.
        fun isLiveVideoStream(): Boolean

        // S1114: launch VR-immersive for the current video from the transport controls row.
        fun onVrLaunchClicked()

        // S1114: true when VR entry is available now (XR device + 3D/VR master toggle + video).
        fun isVrEntryAvailable(): Boolean
        fun onControllerVisibilityChanged(visibility: Int) {}
    }

    // PlayerView inflates custom_player_controls dynamically via controller_layout_id, so no binding exists.
    private fun <T : View> findControl(@IdRes id: Int): T? = binding.playerView.findViewById(id)

    /**
     * Setup all custom ExoPlayer navigation buttons and controls.
     * Called once during PlayerActivity initialization.
     */
    fun setupExoPlayerNavigationButtons() {
        // Keep exo_position / exo_progress / exo_duration clear of landscape nav bar and cutout;
        // bottomPanelsContainer already reserves the bottom nav-bar inset.
        findControl<View>(R.id.exo_bottom_bar)?.applyReservedSideBarPadding()

        // Setup file navigation buttons (previous/next)
        findControl<ImageButton>(R.id.exo_prev_file)?.setOnClickListener {
            UserActionLogger.logButtonClick("ExoPrevFile", "ExoPlayerControlsManager")
            callback.onPreviousFile()
        }

        findControl<ImageButton>(R.id.exo_next_file)?.setOnClickListener {
            UserActionLogger.logButtonClick("ExoNextFile", "ExoPlayerControlsManager")
            callback.onNextFile()
        }

        findControl<ImageButton>(R.id.exo_repeat)?.setOnClickListener {
            UserActionLogger.logButtonClick("PlaybackOrder", "ExoPlayerControlsManager")
            callback.onPlaybackOrderClicked()
        }

        // Setup unified playback control button
        findControl<ImageButton>(R.id.btnPlaybackControl)?.setOnClickListener {
            UserActionLogger.logButtonClick("PlaybackControl", "ExoPlayerControlsManager")
            callback.showPlaybackControlDialog()
        }

        // S1114: VR entry from the transport row - launch immersive mode for current video
        findControl<ImageButton>(R.id.btnVrLaunch)?.setOnClickListener {
            UserActionLogger.logButtonClick("VrLaunch", "ExoPlayerControlsManager")
            callback.onVrLaunchClicked()
        }

        val btnRewind = findControl<ImageButton>(R.id.btnRewind10)
        val btnForward = findControl<ImageButton>(R.id.btnForward30)
        Timber.d("ExoPlayerControlsManager: btnRewind10 = $btnRewind, btnForward30 = $btnForward")

        btnRewind?.setOnClickListener {
            UserActionLogger.logButtonClick("Rewind10", "ExoPlayerControlsManager")
            callback.onSeekBackward(10)
        }

        btnForward?.setOnClickListener {
            UserActionLogger.logButtonClick("Forward10", "ExoPlayerControlsManager")
            callback.onSeekForward(10)
        }

        // Initial playback-order button state
        updatePlaybackOrderButtonState()

        // S0641: the PlayerView controller re-runs its own visibility pass each time it appears, which
        // would re-show the playback-order toggle and seek bar. Re-apply the stream control profile on
        // every controller-show so the trimmed live-stream set stays trimmed.
        // S2895: notify callback so close/exit button visibility syncs with controller visibility.
        binding.playerView.setControllerVisibilityListener(
            PlayerView.ControllerVisibilityListener { visibility ->
                if (visibility == View.VISIBLE) {
                    applyStreamControlProfile()
                    updateVrEntryButtonVisibility()
                }
                callback.onControllerVisibilityChanged(visibility)
            }
        )
        applyStreamControlProfile()
        updateVrEntryButtonVisibility()
    }

    /**
     * S1114: show the VR-entry button in the transport row only when VR entry is available now
     * (XR device + 3D/VR master toggle + video). Re-applied on every controller-show and whenever
     * the host signals an XR-availability change.
     */
    fun updateVrEntryButtonVisibility() {
        val available = callback.isVrEntryAvailable()
        findControl<View>(R.id.btnVrLaunch)?.visibility =
            if (available) View.VISIBLE else View.GONE
    }

    /**
     * S0641: a live video stream has no scrubbable timeline and no in-collection prev/next or
     * rewind/forward on the player surface. Keep only play/pause, the Control-dialog entry, and PiP;
     * hide the seek-bar row, the playback-order toggle, the file prev/next buttons, and the
     * rewind/forward buttons. A normal file restores the full set. Operates by id so it covers both
     * the compact and large control layouts.
     */
    fun applyStreamControlProfile() {
        val isLiveStream = callback.isLiveVideoStream()
        val hiddenForStream = if (isLiveStream) View.GONE else View.VISIBLE
        // exo_position / exo_progress / exo_duration are Media3 library ids (referenced as @id, not @+id).
        findControl<View>(androidx.media3.ui.R.id.exo_position)?.visibility = hiddenForStream
        findControl<View>(androidx.media3.ui.R.id.exo_progress)?.visibility = hiddenForStream
        findControl<View>(androidx.media3.ui.R.id.exo_duration)?.visibility = hiddenForStream
        findControl<View>(R.id.exo_repeat)?.visibility = hiddenForStream
        findControl<View>(R.id.exo_prev_file)?.visibility = hiddenForStream
        findControl<View>(R.id.exo_next_file)?.visibility = hiddenForStream
        findControl<View>(R.id.btnRewind10)?.visibility = hiddenForStream
        findControl<View>(R.id.btnForward30)?.visibility = hiddenForStream
    }

    /**
     * Update the bottom-bar playback-order button from the shared playback-order state.
     */
    fun updatePlaybackOrderButtonState() {
        val repeatButton = findControl<ImageButton>(R.id.exo_repeat)
        val uiState = callback.getPlaybackOrderMode().toPlaybackOrderUiState()
        repeatButton?.setImageResource(uiState.iconResId)
        repeatButton?.alpha = 1.0f
        val modeLabel = binding.root.context.getString(uiState.labelResId)
        repeatButton?.contentDescription =
            binding.root.context.getString(R.string.playback_order_button_desc, modeLabel)
    }

    /**
     * Keep the bottom Control entry point visible for both video and audio playback.
     * The dialog itself narrows audio down to music-relevant controls only.
     */
    fun updateTrackButtonsVisibility(isPlaybackControlSupported: Boolean) {
        findControl<ImageButton>(R.id.btnPlaybackControl)?.visibility =
            if (isPlaybackControlSupported) android.view.View.VISIBLE else android.view.View.GONE
        Timber.d("ExoPlayerControlsManager: Control button visibility updated - supported=$isPlaybackControlSupported")
    }
}
