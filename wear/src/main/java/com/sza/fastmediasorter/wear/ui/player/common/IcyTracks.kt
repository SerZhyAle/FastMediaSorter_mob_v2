package com.sza.fastmediasorter.wear.ui.player.common

import androidx.annotation.OptIn
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.metadata.icy.IcyHeaders

/**
 * FMSAND-6161 (ported from StreamsPlayer STRMOB-0782): the station headers of a stream that is already running. They
 * are announced once, at the head of the stream, so a screen that takes over a running player reads them from the
 * format of its tracks instead.
 */
@OptIn(UnstableApi::class)
internal fun Tracks.icyHeaders(): IcyHeaders? {
    for (group in groups) {
        for (index in 0 until group.length) {
            val metadata = group.getTrackFormat(index).metadata ?: continue
            for (entry in 0 until metadata.length()) {
                (metadata.get(entry) as? IcyHeaders)?.let { return it }
            }
        }
    }
    return null
}
