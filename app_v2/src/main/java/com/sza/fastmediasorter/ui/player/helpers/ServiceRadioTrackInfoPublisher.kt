package com.sza.fastmediasorter.ui.player.helpers

import androidx.media3.common.Player
import com.sza.fastmediasorter.core.playback.RadioTrackInfoWatch
import com.sza.fastmediasorter.core.playback.expectsRadioTrackInfo
import kotlinx.coroutines.CoroutineScope
import timber.log.Timber

/**
 * STREAM-PLAYBACK 2.1 rule 3 on the service path: the notification, the lock screen and the widgets read the
 * session metadata, so an unknown track is stated in the artist line of the current item.
 */
class ServiceRadioTrackInfoPublisher(
    scope: CoroutineScope,
    private val playerProvider: () -> Player?,
    private val indication: () -> String,
) {
    private val watch = RadioTrackInfoWatch(scope) { unavailable -> if (unavailable) publish() }

    /** The catalog radio at [url] is ready; ignored when the player has moved on or the item is not live. */
    fun onRadioReady(url: String) {
        val player = playerProvider() ?: return
        val currentUrl = player.currentMediaItem?.localConfiguration?.uri?.toString()
        if (currentUrl == url && player.expectsRadioTrackInfo(url)) watch.onAudioFlowing()
    }

    fun onTrack() = watch.onTrack(true)

    fun reset() = watch.reset()

    // Only a blank artist line is taken: a track writes its own artist over the indication when it arrives.
    private fun publish() {
        val player = playerProvider() ?: return
        val current = player.currentMediaItem?.takeIf { it.mediaMetadata.artist.isNullOrBlank() } ?: return
        val updated = current.buildUpon()
            .setMediaMetadata(current.mediaMetadata.buildUpon().setArtist(indication()).build())
            .build()
        try {
            player.replaceMediaItem(player.currentMediaItemIndex, updated)
        } catch (e: IllegalStateException) {
            Timber.w(e, "ServiceRadioTrackInfoPublisher: indication update skipped")
        }
    }
}
