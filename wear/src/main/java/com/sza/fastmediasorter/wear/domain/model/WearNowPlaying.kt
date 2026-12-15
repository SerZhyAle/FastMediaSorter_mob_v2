package com.sza.fastmediasorter.wear.domain.model

/**
 * Launch target metadata for a played file stored alongside now-playing state.
 *
 * Non-null [sourceId] identifies a file inside a configured network source; null [sourceId]
 * identifies a local watch file.
 */
data class WearNowPlayingFileTarget(
    val uri: String,
    val name: String,
    val mimeType: String,
    val sourceId: String? = null
)

/**
 * S2047: pure domain representation of the watch's now playing / last played track state.
 *
 * Truthful in two states: [isPlaying] is true during active playback, and false after playback stops
 * while preserving [title] and [subtitle] for the "last played" complication display.
 */
data class WearNowPlaying(
    val title: String,
    val subtitle: String?,
    val isPlaying: Boolean,
    val updatedAtEpochMs: Long,
    val streamUrl: String? = null,
    val fileTarget: WearNowPlayingFileTarget? = null
) {
    val hasContent: Boolean
        get() = title.isNotBlank()

    companion object {
        val EMPTY = WearNowPlaying(
            title = "",
            subtitle = null,
            isPlaying = false,
            updatedAtEpochMs = 0L,
            streamUrl = null,
            fileTarget = null
        )
    }
}
