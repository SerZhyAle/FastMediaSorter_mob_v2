package com.sza.fastmediasorter.wear.ui.player.common

import com.sza.fastmediasorter.wear.domain.model.SOURCE_ID_LOCAL
import com.sza.fastmediasorter.wear.domain.model.SOURCE_ID_STREAM
import com.sza.fastmediasorter.wear.domain.model.WearMediaFile
import com.sza.fastmediasorter.wear.domain.model.WearNowPlayingFileTarget
import com.sza.fastmediasorter.wear.domain.repository.SelectedMedia

internal const val NOW_PLAYING_AUDIO_MIME = "audio/*"
internal const val NOW_PLAYING_VIDEO_MIME = "video/*"

internal fun effectiveNowPlayingMimeType(mimeType: String?, defaultMimeType: String): String {
    val trimmed = mimeType?.trim().orEmpty()
    return if (trimmed.startsWith("audio/", ignoreCase = true) || trimmed.startsWith("video/", ignoreCase = true)) {
        trimmed
    } else {
        defaultMimeType
    }
}

internal fun resolveNowPlayingFileTarget(
    mediaFile: WearMediaFile?,
    selected: SelectedMedia?,
    defaultMimeType: String,
    networkSourceIdOverride: String? = null,
    isDirectStream: Boolean = selected?.isDirectStream == true
): WearNowPlayingFileTarget? {
    if (isDirectStream || mediaFile == null) {
        return null
    }
    val candidateSourceId = networkSourceIdOverride ?: selected?.takeIf { it.isNetworkSource }?.sourceId
    val effectiveSourceId = candidateSourceId?.takeIf {
        it.isNotBlank() && it != SOURCE_ID_LOCAL && it != SOURCE_ID_STREAM
    }
    val rawUri = if (effectiveSourceId != null) {
        selected?.streamUri?.takeIf { it.isNotBlank() } ?: mediaFile.uri.toString()
    } else {
        mediaFile.uri.toString()
    }
    return if (rawUri.isBlank() || mediaFile.name.isBlank()) {
        null
    } else {
        WearNowPlayingFileTarget(
            uri = rawUri,
            name = mediaFile.name,
            mimeType = effectiveNowPlayingMimeType(mediaFile.mimeType, defaultMimeType),
            sourceId = effectiveSourceId
        )
    }
}
