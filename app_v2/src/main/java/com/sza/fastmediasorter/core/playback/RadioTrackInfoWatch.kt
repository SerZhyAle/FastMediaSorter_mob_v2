package com.sza.fastmediasorter.core.playback

import androidx.media3.common.C
import androidx.media3.common.Player
import com.sza.fastmediasorter.domain.player.BroadcastPlaybackSessions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * STREAM-PLAYBACK 2.1 rule 3: decides when a radio surface must say that track metadata is unavailable.
 * A station without in-band ICY (no `icy-metaint`, HLS radio) simply never delivers a title, so the absence
 * is knowable only after audio has flowed for a while without one. A title that arrives later wins at once.
 */
class RadioTrackInfoWatch(
    private val scope: CoroutineScope,
    private val onChanged: (Boolean) -> Unit,
) {
    var isUnavailable = false
        private set

    private var audioFlowing = false
    private var hasTrack = false
    private var graceJob: Job? = null

    /** Audio reaches the listener; the first call of a session starts the grace period. */
    fun onAudioFlowing() {
        audioFlowing = true
        armIfNeeded()
    }

    /** The stream named its current track (true) or withdrew it with a blank title (false). */
    fun onTrack(present: Boolean) {
        hasTrack = present
        if (present) {
            graceJob?.cancel()
            publish(false)
        } else {
            armIfNeeded()
        }
    }

    /** A new station, a stop or a pause: forgets the session. */
    fun reset() {
        graceJob?.cancel()
        audioFlowing = false
        hasTrack = false
        publish(false)
    }

    private fun armIfNeeded() {
        val awaitingTrack = audioFlowing && !hasTrack
        if (!awaitingTrack || isUnavailable || graceJob?.isActive == true) return
        graceJob = scope.launch {
            delay(GRACE_MS)
            publish(true)
        }
    }

    private fun publish(unavailable: Boolean) {
        if (isUnavailable == unavailable) return
        isUnavailable = unavailable
        onChanged(unavailable)
    }

    companion object {
        // Long enough for the first metadata block of a slow station, which arrives after metaint bytes.
        const val GRACE_MS = 10_000L
    }
}

/**
 * Only a live radio is expected to name its track: a finite file has none to miss, and a broadcast from
 * another device (LIVE-BROADCAST) carries none by design.
 */
fun Player.expectsRadioTrackInfo(url: String): Boolean =
    (isCurrentMediaItemLive || duration == C.TIME_UNSET) && BroadcastPlaybackSessions.forUrl(url) == null
