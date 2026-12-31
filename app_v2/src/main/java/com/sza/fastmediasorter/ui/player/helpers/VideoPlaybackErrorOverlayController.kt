package com.sza.fastmediasorter.ui.player.helpers

import androidx.core.view.isVisible
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.PlayerVideoErrorOverlayContentBinding
import timber.log.Timber

/**
 * Controls the in-player playback and image decode error overlay inside the media frame.
 *
 * Keeps error state readable on screen (instead of a bare spinner, black screen, or a disappearing
 * toast over Copy/Move panels) and preserves its state across portrait/landscape re-inflation via
 * [rebind]. [overlayBinding] is read on every use because re-inflation replaces the host binding.
 */
class VideoPlaybackErrorOverlayController(
    private val overlayBinding: () -> PlayerVideoErrorOverlayContentBinding?,
    private val onOpenExternal: (filePath: String) -> Unit,
    private val onNextFile: () -> Unit,
    private val onShowDetails: (title: String, message: String, details: String) -> Unit = { _, _, _ -> },
    private val isInPictureInPicture: () -> Boolean = { false },
) {

    private sealed interface DisplayedError {
        val hasNextFile: Boolean
        val technicalDetails: String?

        data class VideoError(
            val reason: VideoPlaybackErrorReason,
            val filePath: String,
            val isLocalFile: Boolean,
            override val hasNextFile: Boolean,
            override val technicalDetails: String? = null,
        ) : DisplayedError

        data class ImageError(
            val fileName: String,
            val message: String,
            override val hasNextFile: Boolean,
            override val technicalDetails: String? = null,
        ) : DisplayedError
    }

    private var currentError: DisplayedError? = null

    val isVisible: Boolean
        get() = overlay()?.root?.isVisible == true

    fun show(
        reason: VideoPlaybackErrorReason,
        filePath: String,
        isLocalFile: Boolean,
        hasNextFile: Boolean,
        technicalDetails: String? = null,
    ) {
        val state = DisplayedError.VideoError(
            reason = reason,
            filePath = filePath,
            isLocalFile = isLocalFile,
            hasNextFile = hasNextFile,
            technicalDetails = technicalDetails,
        )
        currentError = state
        render(state)
    }

    fun showImageError(
        fileName: String,
        message: String,
        hasNextFile: Boolean,
        technicalDetails: String? = null,
    ) {
        val state = DisplayedError.ImageError(
            fileName = fileName,
            message = message,
            hasNextFile = hasNextFile,
            technicalDetails = technicalDetails,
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
        val detailsButton = overlay.btnVideoErrorDetails

        val showOpenButton = when (state) {
            is DisplayedError.VideoError -> {
                overlay.tvVideoErrorTitle.setText(R.string.player_video_error_title)
                overlay.tvVideoErrorMessage.setText(state.reason.messageResId(state.isLocalFile))
                val canOpenExternal = state.reason != VideoPlaybackErrorReason.NETWORK_OR_IO
                if (canOpenExternal) {
                    openButton.setOnClickListener { onOpenExternal(state.filePath) }
                } else {
                    openButton.setOnClickListener(null)
                }
                canOpenExternal
            }
            is DisplayedError.ImageError -> {
                if (state.fileName.isNotBlank()) {
                    overlay.tvVideoErrorTitle.text = state.fileName
                } else {
                    overlay.tvVideoErrorTitle.setText(R.string.player_image_error_title)
                }
                overlay.tvVideoErrorMessage.text = state.message
                openButton.setOnClickListener(null)
                false
            }
        }
        openButton.isVisible = showOpenButton

        nextButton.isVisible = state.hasNextFile
        nextButton.setOnClickListener {
            hide()
            onNextFile()
        }

        val details = state.technicalDetails?.takeIf { it.isNotBlank() }
        detailsButton.isVisible = details != null
        if (details != null) {
            detailsButton.setOnClickListener {
                onShowDetails(
                    overlay.tvVideoErrorTitle.text.toString(),
                    overlay.tvVideoErrorMessage.text.toString(),
                    details,
                )
            }
        } else {
            detailsButton.setOnClickListener(null)
        }

        // A PiP window is too small to read the message and takes no touch, so the error waits for
        // the expanded window; the host calls rebind() on every PiP change.
        val isShown = !isInPictureInPicture()
        container.isVisible = isShown
        container.bringToFront()

        // Move keyboard/D-pad focus to the first available action when navigating without touch.
        if (isShown && !container.isInTouchMode) {
            val focusTarget = when {
                showOpenButton -> openButton
                state.hasNextFile -> nextButton
                details != null -> detailsButton
                else -> null
            }
            focusTarget?.requestFocus()
        }

        when (state) {
            is DisplayedError.VideoError -> Timber.i(
                "VideoPlaybackErrorOverlay: shown reason=%s local=%s hasNext=%s hasDetails=%s",
                state.reason.name,
                state.isLocalFile,
                state.hasNextFile,
                details != null,
            )
            is DisplayedError.ImageError -> Timber.i(
                "VideoPlaybackErrorOverlay: shown image error hasName=%s hasNext=%s hasDetails=%s",
                state.fileName.isNotBlank(),
                state.hasNextFile,
                details != null,
            )
        }
    }

    private fun overlay(): PlayerVideoErrorOverlayContentBinding? = overlayBinding()
}
