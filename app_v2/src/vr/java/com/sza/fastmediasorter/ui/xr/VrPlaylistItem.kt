package com.sza.fastmediasorter.ui.xr

import com.sza.fastmediasorter.core.xr.VrMediaType

/**
 * One file of the list an immersive session pages through. The type is carried and never guessed from
 * the extension: the caller reads it off the domain model.
 *
 * @property sourcePath the path the caller lists the file under, null when no list named it.
 */
data class VrPlaylistItem(
    val source: VrPlaybackSource,
    val mediaType: VrMediaType,
    val sourcePath: String? = null,
) {
    /** Shown as one picture. A GIF is one too: the quad takes a single frame of it. */
    val isStill: Boolean get() = mediaType != VrMediaType.VIDEO && !source.isLive
}
