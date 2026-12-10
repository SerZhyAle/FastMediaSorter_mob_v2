package com.sza.fastmediasorter.ui.player.helpers

import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import com.sza.fastmediasorter.ui.player.PlayerActivity
import com.sza.fastmediasorter.ui.player.state.PlayerImageEditMode
import timber.log.Timber

// Hides system bars and command panels while imageEditMode != NONE (S0127).
class PlayerImmersiveModeManager(
    private val activity: PlayerActivity,
    private val safeViews: PlayerBindingSafeViews
) {

    // Seeded from state because a layout rebind recreates this manager while an edit mode may be on.
    private var editModeApplied = activity.viewModel.state.value.imageEditMode != PlayerImageEditMode.NONE

    fun apply(mode: PlayerImageEditMode) {
        if (mode != PlayerImageEditMode.NONE) {
            editModeApplied = true
            enter()
        } else if (editModeApplied) {
            // The observer replays NONE on every return to the screen; leaving a mode that was never
            // entered would overwrite the user's full-screen choice.
            editModeApplied = false
            exit()
        }
    }

    private fun enter() {
        activity.activityBinding.topCommandPanel.isVisible = false
        activity.activityBinding.tvFileNameOverlay.isVisible = false
        safeViews.copyToPanel.isVisible = false
        safeViews.moveToPanel.isVisible = false
        hideSystemBars()
    }

    private fun exit() {
        showSystemBars()
        activity.viewModel.enterCommandPanelMode()
        activity.updatePanelVisibility(activity.viewModel.state.value.showCommandPanel)
    }

    private fun hideSystemBars() {
        try {
            val controller = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
            controller.hide(WindowInsetsCompat.Type.systemBars())
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        } catch (e: Exception) {
            Timber.w(e, "hideSystemBars failed")
        }
    }

    private fun showSystemBars() {
        try {
            val controller = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
            controller.show(WindowInsetsCompat.Type.systemBars())
        } catch (e: Exception) {
            Timber.w(e, "showSystemBars failed")
        }
    }
}
