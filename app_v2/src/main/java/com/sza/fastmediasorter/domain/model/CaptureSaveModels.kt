package com.sza.fastmediasorter.domain.model

import com.sza.fastmediasorter.data.capture.SaveResult

/**
 * How a camera capture ended. [fallback] is set when it landed somewhere other than the first target;
 * [openableLocation] is the file path or content URI this device can show - for a network destination
 * the view copy, null when nothing on this device holds the capture.
 */
data class CapturedMediaSave(
    val result: SaveResult,
    val fallback: CaptureSaveFallback? = null,
    val openableLocation: String? = null,
)

/** [folderLabel] is where the file landed; [unavailableName] is null when the chosen folder is gone. */
data class CaptureSaveFallback(val folderLabel: String, val unavailableName: String?)

/** How a mirror capture ended; [fallback] is set when it was saved somewhere other than the first choice. */
data class MirrorSaveOutcome(val saved: Boolean, val fallback: CaptureSaveFallback? = null)
