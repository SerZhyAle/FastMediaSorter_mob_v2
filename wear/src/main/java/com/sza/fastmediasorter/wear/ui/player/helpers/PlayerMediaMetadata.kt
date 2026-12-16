package com.sza.fastmediasorter.wear.ui.player.helpers

import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import com.sza.fastmediasorter.wear.domain.model.WearMediaFile
import com.sza.fastmediasorter.wear.domain.playback.NetworkAudioCopy

/**
 * What the player and the media session show for [this] file: its tag title, else its name, with the artist and
 * the cover when the file has them. One mapping for every load path, so a first open, a page turn and a hand-back
 * describe the same track the same way.
 */
internal fun WearMediaFile.toPlayerMetadata(): MediaMetadata =
    MediaMetadata.Builder()
        .setTitle(title?.takeIf { it.isNotBlank() } ?: name)
        .setArtist(artist?.takeIf { it.isNotBlank() })
        .apply { albumArt?.let { setArtworkUri(it) } }
        .build()

/**
 * The item a player is given for [this] address. A network [copy] travels as the item's tag, which is what tells the
 * player's sources that the file is still being written and where it really ends (FMSAND-4490).
 */
internal fun Uri.toPlayerItem(metadata: MediaMetadata?, copy: NetworkAudioCopy? = null): MediaItem =
    MediaItem.Builder()
        .setUri(this)
        .setTag(copy?.content)
        .apply { metadata?.let { setMediaMetadata(it) } }
        .build()
