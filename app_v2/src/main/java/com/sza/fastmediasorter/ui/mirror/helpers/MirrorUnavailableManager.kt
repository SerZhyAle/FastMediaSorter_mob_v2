package com.sza.fastmediasorter.ui.mirror.helpers

import android.view.View
import androidx.annotation.StringRes
import androidx.core.view.children
import androidx.core.view.isVisible
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.ActivityMirrorBinding

/**
 * The mirror's unavailable state (SMALL-TOOLS rule 4): the screen stays open, names the real reason in
 * one line, offers the one action that can change it, and disarms everything that needs a camera.
 * Close, backlight and help stay live.
 */
class MirrorUnavailableManager(private val binding: ActivityMirrorBinding) {

    /** [actionRes] is null where nothing the user presses can change the reason. */
    enum class Reason(@StringRes val messageRes: Int, @StringRes val actionRes: Int?) {
        PERMISSION_DENIED(R.string.mirror_unavailable_permission, R.string.grant_permission),
        PERMISSION_BLOCKED(R.string.mirror_unavailable_permission, R.string.perm_btn_open_system_settings),
        NO_FRONT_CAMERA(R.string.mirror_unavailable_no_front_camera, null),
        CAMERA_FAILED(R.string.mirror_unavailable_camera_failed, R.string.retry),
    }

    fun show(reason: Reason, onAction: () -> Unit = {}) {
        binding.tvMirrorUnavailableReason.setText(reason.messageRes)
        val actionRes = reason.actionRes
        binding.btnMirrorUnavailableAction.isVisible = actionRes != null
        if (actionRes != null) {
            binding.btnMirrorUnavailableAction.setText(actionRes)
            binding.btnMirrorUnavailableAction.setOnClickListener { onAction() }
        }
        binding.mirrorUnavailablePanel.isVisible = true
        armCameraControls(armed = false)
        if (actionRes != null) binding.btnMirrorUnavailableAction.requestFocus()
    }

    /** A no-op while the panel is hidden, so a rebind never re-arms a shutter that is mid-capture. */
    fun hide() {
        if (!binding.mirrorUnavailablePanel.isVisible) return
        binding.mirrorUnavailablePanel.isVisible = false
        armCameraControls(armed = true)
    }

    private fun armCameraControls(armed: Boolean) {
        val controls: List<View> = listOf(
            binding.btnMirrorPhoto,
            binding.btnMirrorVideo,
            binding.btnMirrorFlip,
        ) + binding.mirrorCornerBottomStart.children.toList()
        controls.forEach {
            it.isEnabled = armed
            it.alpha = if (armed) ARMED_ALPHA else DISARMED_ALPHA
        }
    }

    private companion object {
        const val ARMED_ALPHA = 1.0f
        const val DISARMED_ALPHA = 0.38f
    }
}
