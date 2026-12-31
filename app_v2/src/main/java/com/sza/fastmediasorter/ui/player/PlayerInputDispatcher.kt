package com.sza.fastmediasorter.ui.player

import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import com.sza.fastmediasorter.domain.input.InputSurface
import com.sza.fastmediasorter.domain.model.GamepadAction
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.utils.UserActionLogger

/** Routes key/motion/gamepad input for [PlayerActivity] - extracted to keep the host class under the 1000-LOC budget. */
internal class PlayerInputDispatcher(private val activity: PlayerActivity) {

    private companion object {
        const val VIDEO_REMOTE_SEEK_SECONDS = 10
    }

    // Tracks a keyCode whose ACTION_DOWN was consumed here so its matching ACTION_UP is not
    // forwarded to Android's ViewRootImpl (which triggers onBackPressed or clicks on UP).
    private var swallowNextKeyUpCode: Int? = null

    fun onKeyDown(keyCode: Int, event: KeyEvent?, superHandler: (Int, KeyEvent?) -> Boolean): Boolean {
        UserActionLogger.logKey(
            keyCode,
            event?.action ?: KeyEvent.ACTION_DOWN,
            KeyEvent.keyCodeToString(keyCode),
            "PlayerActivity"
        )
        if ((keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_ESCAPE) &&
            activity.pdfViewerManager.isInFullscreenMode()
        ) {
            activity.pdfViewerManager.exitFullscreenMode()
            return true
        }
        return activity.keyboardHandler.handleKeyDown(keyCode, event) || superHandler(keyCode, event)
    }

    fun dispatchKeyEvent(event: KeyEvent, superHandler: (KeyEvent) -> Boolean): Boolean {
        if (activity.blackScreenOverlayManager.isVisible) {
            return activity.blackScreenOverlayManager.onHostKeyEvent(event) || superHandler(event)
        }
        if (event.action == KeyEvent.ACTION_UP && swallowNextKeyUpCode == event.keyCode) {
            swallowNextKeyUpCode = null
            return true
        }
        if (handleHintOverlayKeyEvent(event)) return true
        if (handleTvVideoRemoteKeyEvent(event)) return true
        // Gamepad buttons intercepted before onKeyDown so input routing stays in one place.
        // BT keyboard / remote keys fall through to super -> onKeyDown -> keyboardHandler.
        val action = activity.gamepadInputManager.handleKeyEvent(event, InputSurface.PLAYER)
        if (action is GamepadAction.PlayerAction && routePlayerGamepadAction(action)) return true
        // Consume unbound gamepad buttons (except B, which keeps platform Back fallback) so
        // Android's InputManager cannot synthesize fallback keys such as KEYCODE_DEL for X.
        if (shouldConsumeUnboundGamepadButton(event)) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                swallowNextKeyUpCode = event.keyCode
            }
            return true
        }
        return superHandler(event)
    }

    private fun shouldConsumeUnboundGamepadButton(event: KeyEvent): Boolean {
        val isGamepadSource = (event.source and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
            (event.source and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
        return isGamepadSource &&
            KeyEvent.isGamepadButton(event.keyCode) &&
            event.keyCode != KeyEvent.KEYCODE_BUTTON_B &&
            !activity.keyboardHandler.textInputFocused() &&
            !activity.keyboardHandler.callback.hasModalInput()
    }

    /** Dismisses a visible touch-zone hint on confirm/back and traps D-pad focus underneath it. */
    private fun handleHintOverlayKeyEvent(event: KeyEvent): Boolean {
        if (!activity.touchZoneSetupManager.isHintOverlayVisible()) return false
        return when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_SPACE,
            KeyEvent.KEYCODE_BACK,
            KeyEvent.KEYCODE_ESCAPE -> {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    activity.touchZoneSetupManager.dismissHintOverlay()
                    swallowNextKeyUpCode = event.keyCode
                }
                true
            }
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT -> true
            else -> false
        }
    }

    /**
     * Handles TV remote D-pad keys during video playback before ViewRootImpl focus search can
     * move focus into copy/move or top-panel navigation buttons.
     */
    private fun handleTvVideoRemoteKeyEvent(event: KeyEvent): Boolean {
        val canHandle = activity.isTvExperience() &&
            activity.viewModel.state.value.currentFile?.type == MediaType.VIDEO &&
            !activity.keyboardHandler.textInputFocused() &&
            !activity.keyboardHandler.callback.hasModalInput() &&
            !isFocusInInteractivePlayerControl()
        if (!canHandle) return false
        return when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER -> handleTvVideoCenterKey(event)
            KeyEvent.KEYCODE_DPAD_LEFT -> handleTvVideoSeekKey(event, forward = false)
            KeyEvent.KEYCODE_DPAD_RIGHT -> handleTvVideoSeekKey(event, forward = true)
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN -> handleTvVideoRevealControlsKey(event)
            else -> false
        }
    }

    private fun handleTvVideoCenterKey(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return false
        if (event.repeatCount == 0) {
            activity.keyboardHandler.callback.getActivePlayer()?.let { player ->
                if (player.isPlaying) player.pause() else player.play()
            }
            activity.activityBinding.playerView.showController()
            focusVideoPlayPauseButton()
            swallowNextKeyUpCode = event.keyCode
        }
        return true
    }

    private fun handleTvVideoSeekKey(event: KeyEvent, forward: Boolean): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return false
        if (forward) {
            activity.keyboardHandler.callback.onSeekForward(VIDEO_REMOTE_SEEK_SECONDS)
        } else {
            activity.keyboardHandler.callback.onSeekBackward(VIDEO_REMOTE_SEEK_SECONDS)
        }
        activity.activityBinding.playerView.showController()
        swallowNextKeyUpCode = event.keyCode
        return true
    }

    private fun handleTvVideoRevealControlsKey(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return false
        if (event.repeatCount == 0) {
            activity.activityBinding.playerView.showController()
            focusVideoPlayPauseButton()
            swallowNextKeyUpCode = event.keyCode
        }
        return true
    }

    private fun isFocusInInteractivePlayerControl(): Boolean {
        val focus = activity.currentFocus
        val binding = activity.activityBinding
        val safeViews = activity.safeViews
        return when {
            focus == null || !focus.isShown -> false
            isDescendantOf(focus, binding.playerView) -> binding.playerView.isControllerFullyVisible
            else -> isDescendantOf(focus, binding.topCommandPanel) ||
                isDescendantOf(focus, safeViews.copyToPanel) ||
                isDescendantOf(focus, safeViews.moveToPanel) ||
                isDescendantOf(focus, binding.controlsOverlay)
        }
    }

    private fun isDescendantOf(view: View, ancestor: View): Boolean {
        var current: View? = view
        while (current != null) {
            if (current === ancestor) return true
            current = current.parent as? View
        }
        return false
    }

    private fun focusVideoPlayPauseButton() {
        activity.activityBinding.playerView
            .findViewById<View>(androidx.media3.ui.R.id.exo_play_pause)
            ?.requestFocus()
    }

    fun dispatchGenericMotionEvent(event: MotionEvent, superHandler: (MotionEvent) -> Boolean): Boolean {
        if (activity.blackScreenOverlayManager.isVisible) {
            activity.blackScreenOverlayManager.onHostMotionEvent()
            return true
        }
        // S0289 Phase 08: gamepad analog stays player-specific; pointer events fall through to the
        // bespoke player-mouse handler first, then to the shared BaseActivity foundation.
        val action = activity.gamepadInputManager.handleMotionEvent(event, InputSurface.PLAYER)
        return (action is GamepadAction.PlayerAction && routePlayerGamepadAction(action)) ||
            activity.keyboardHandler.handlePointerEvent(activity.window.decorView, event) ||
            superHandler(event)
    }

    /** Routes a [GamepadAction.PlayerAction] to the same callbacks used by keyboard input. */
    private fun routePlayerGamepadAction(action: GamepadAction.PlayerAction): Boolean {
        val callback = activity.keyboardHandler.callback
        when (action) {
            is GamepadAction.PlayerAction.PlayPause -> activity.viewModel.togglePause()
            is GamepadAction.PlayerAction.Next -> callback.onNextFile()
            is GamepadAction.PlayerAction.Prev -> callback.onPreviousFile()
            is GamepadAction.PlayerAction.Seek -> {
                val seconds = (action.ms / 1000L).toInt()
                if (action.ms >= 0L) callback.onSeekForward(seconds) else callback.onSeekBackward(-seconds)
            }
            is GamepadAction.PlayerAction.Volume -> callback.onChangeVolume(if (action.up) +1 else -1)
            is GamepadAction.PlayerAction.ToggleHud -> callback.onToggleCommandPanel()
            is GamepadAction.PlayerAction.ToggleHints -> callback.onShowHelp()
            is GamepadAction.PlayerAction.Exit -> callback.onExitPlayer()
        }
        return true
    }
}
