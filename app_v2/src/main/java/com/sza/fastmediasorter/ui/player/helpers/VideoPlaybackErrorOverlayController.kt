package com.sza.fastmediasorter.ui.player.helpers

import android.view.View
import android.widget.TextView
import androidx.core.view.isVisible
import com.google.android.material.button.MaterialButton
import com.sza.fastmediasorter.R
import timber.log.Timber

/**
 * Controls the in-player video/audio playback error overlay inside the media frame.
 *
 * Keeps error state readable on screen (instead of a bare spinner or a disappearing toast over
 * Copy/Move panels) and preserves its state across portrait/landscape re-inflation via [rebindRoot].
 */
class VideoPlaybackErrorOverlayController(
    private var root: View,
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
        get() = root.findViewById<View>(R.id.videoErrorOverlayContainer)?.isVisible == true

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
        root.findViewById<View>(R.id.videoErrorOverlayContainer)?.isVisible = false
    }

    fun rebindRoot(newRoot: View) {
        root = newRoot
        val active = currentError
        if (active != null) {
            render(active)
        } else {
            root.findViewById<View>(R.id.videoErrorOverlayContainer)?.isVisible = false
        }
    }

    private fun render(state: DisplayedError) {
        val container = root.findViewById<View>(R.id.videoErrorOverlayContainer) ?: return
        val messageView = container.findViewById<TextView>(R.id.tvVideoErrorMessage)
        val openButton = container.findViewById<MaterialButton>(R.id.btnVideoErrorOpenExternal)
        val nextButton = container.findViewById<MaterialButton>(R.id.btnVideoErrorNext)

        messageView?.setText(state.reason.messageResId(state.isLocalFile))

        openButton?.isVisible = state.isLocalFile
        openButton?.setOnClickListener {
            onOpenExternal(state.filePath)
        }

        nextButton?.isVisible = state.hasNextFile
        nextButton?.setOnClickListener {
            hide()
            onNextFile()
        }

        container.isVisible = true

        // Move keyboard/D-pad focus to the first available action when navigating without touch.
        if (!container.isInTouchMode) {
            val focusTarget = when {
                state.isLocalFile && openButton != null -> openButton
                state.hasNextFile && nextButton != null -> nextButton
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
}
