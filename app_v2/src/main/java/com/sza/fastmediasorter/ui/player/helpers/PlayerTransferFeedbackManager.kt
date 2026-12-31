package com.sza.fastmediasorter.ui.player.helpers

import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.isVisible
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.ui.player.PlayerActivity

/**
 * Renders the non-covering transfer status bar inside the player media area, above Copy/Move
 * destination panels, so copy progress and completion actions never block bottom buttons.
 */
internal class PlayerTransferFeedbackManager(
    private val activity: PlayerActivity,
) {
    private val dismissRunnable = Runnable { dismiss() }

    fun showCopying(destinationName: String) {
        withBarViews { bar, message ->
            val openButton = activity.safeViews.btnTransferFeedbackOpen
            val undoButton = activity.safeViews.btnTransferFeedbackUndo

            bar.removeCallbacks(dismissRunnable)
            message.text = activity.getString(R.string.msg_copy_started, destinationName)
            openButton?.setOnClickListener(null)
            openButton?.isVisible = false
            undoButton?.setOnClickListener(null)
            undoButton?.isVisible = false
            bar.isVisible = true
            bar.postDelayed(dismissRunnable, COPYING_FALLBACK_TIMEOUT_MS)
        }
    }

    fun showCopied(
        destinationName: String,
        destinationResourceId: Long?,
        canUndo: Boolean,
        onOpen: () -> Unit,
        onUndo: () -> Unit,
    ) {
        withBarViews { bar, message ->
            val openButton = activity.safeViews.btnTransferFeedbackOpen
            val undoButton = activity.safeViews.btnTransferFeedbackUndo

            bar.removeCallbacks(dismissRunnable)
            message.text = activity.getString(R.string.msg_copy_success, destinationName)

            val showOpen = destinationResourceId != null && destinationResourceId > 0L
            openButton?.isVisible = showOpen
            openButton?.setOnClickListener(
                if (showOpen) {
                    {
                        dismiss()
                        onOpen()
                    }
                } else {
                    null
                },
            )

            undoButton?.isVisible = canUndo
            undoButton?.setOnClickListener(
                if (canUndo) {
                    {
                        dismiss()
                        onUndo()
                    }
                } else {
                    null
                },
            )

            bar.isVisible = true
            bar.postDelayed(dismissRunnable, AUTO_DISMISS_MS)
        }
    }

    fun dismiss() {
        val bar = activity.safeViews.playerTransferFeedbackBar ?: return
        bar.removeCallbacks(dismissRunnable)
        bar.isVisible = false
        activity.safeViews.btnTransferFeedbackOpen?.setOnClickListener(null)
        activity.safeViews.btnTransferFeedbackUndo?.setOnClickListener(null)
    }

    private inline fun withBarViews(block: (LinearLayout, TextView) -> Unit) {
        if (activity.isFinishing || activity.isDestroyed) return
        val bar = activity.safeViews.playerTransferFeedbackBar
        val message = activity.safeViews.tvTransferFeedbackMessage
        if (bar != null && message != null) {
            block(bar, message)
        }
    }

    companion object {
        private const val AUTO_DISMISS_MS = 6_000L
        private const val COPYING_FALLBACK_TIMEOUT_MS = 30_000L
    }
}
