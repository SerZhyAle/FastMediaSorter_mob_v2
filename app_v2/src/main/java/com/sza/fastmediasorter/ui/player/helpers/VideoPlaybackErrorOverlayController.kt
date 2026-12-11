package com.sza.fastmediasorter.ui.player.helpers

import androidx.core.view.isVisible
import com.sza.fastmediasorter.databinding.PlayerVideoErrorOverlayContentBinding
import timber.log.Timber

/**
 * Controls the in-player video/audio playback error overlay inside the media frame.
 *
 * Keeps error state readable on screen (instead of a bare spinner or a disappearing toast over
 * Copy/Move panels) and preserves its state across portrait/landscape re-inflation via [rebind].
 * [overlayBinding] is read on every use because re-inflation replaces the host binding.
 */
class VideoPlaybackErrorOverlayController(
    private val overlayBinding: () -> PlayerVideoErrorOverlayContentBinding?,
    private val onOpenExternal: (filePath: String) -> Unit,
    private val onNextFile: () -> Unit,
) {

    private data class DisplayedError(
        val reason: VideoPlaybackErrorReason,
        val filePath: String,
        val isLocalFile: Boolean,
        val hasNextFile: Boolean,
    )

    private var currentError: DisplayedError? = null

    val isVisible: Boolean
        get() = overlay()?.root?.isVisible == true

    fun show(
        reason: VideoPlaybackErrorReason,
        filePath: String,
        isLocalFile: Boolean,
        hasNextFile: Boolean,
    ) {
        val state = DisplayedError(
            reason = reason,
            filePath = filePath,
            isLocalFile = isLocalFile,
            hasNextFile = hasNextFile,
        )
        currentError = state
        render(state)
    }

    fun hide() {
        currentError = null
        overlay()?.root?.isVisible = false
    }

    fun rebind() {
        val active = currentError
        if (active != null) {
            render(active)
        } else {
            overlay()?.root?.isVisible = false
        }
    }

    private fun render(state: DisplayedError) {
        val overlay = overlay() ?: return
        val container = overlay.root
        val openButton = overlay.btnVideoErrorOpenExternal
        val nextButton = overlay.btnVideoErrorNext

        overlay.tvVideoErrorMessage.setText(state.reason.messageResId(state.isLocalFile))

        openButton.isVisible = state.isLocalFile
        openButton.setOnClickListener {
            onOpenExternal(state.filePath)
        }

        nextButton.isVisible = state.hasNextFile
        nextButton.setOnClickListener {
            hide()
            onNextFile()
        }

        container.isVisible = true

        // Move keyboard/D-pad focus to the first available action when navigating without touch.
        if (!container.isInTouchMode) {
            val focusTarget = when {
                state.isLocalFile -> openButton
                state.hasNextFile -> nextButton
                else -> null
            }
            focusTarget?.requestFocus()
        }

        Timber.i(
            "VideoPlaybackErrorOverlay: shown reason=%s local=%s hasNext=%s",
            state.reason.name,
            state.isLocalFile,
            state.hasNextFile,
        )
    }

    private fun overlay(): PlayerVideoErrorOverlayContentBinding? = overlayBinding()
}
