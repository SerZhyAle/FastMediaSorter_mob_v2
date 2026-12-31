package com.sza.fastmediasorter.wear.service.helpers

import androidx.media3.exoplayer.ExoPlayer
import com.sza.fastmediasorter.wear.domain.playback.WearElapsedCarry
import javax.inject.Inject
import javax.inject.Singleton

/**
 * A running player on its way from one owner to the other.
 *
 * @param positionMs where the player stood when it was let go.
 * @param elapsedCarry FMSAND-6099: listening time carried before the player's current live item; null for seekable
 *   items, whose [positionMs] is the whole answer.
 */
class WearHandedPlayer(
    val player: ExoPlayer,
    val positionMs: Long,
    val elapsedCarry: WearElapsedCarry?
)

/**
 * FMSAND-6161 (ported from StreamsPlayer STRMOB-0782): moves the one running player between the audio screen and the
 * playback service, so the sound never stops for a second connection to the same stream or track.
 *
 * Ownership is exclusive at every moment. The giver detaches from the player and never touches it again; whoever
 * receives it from here releases it. While an offer waits in the slot nobody drives the player, and the first caller of
 * [withdraw] - the starting service, or a screen that came back sooner - is its new owner.
 *
 * Main thread only, like the players it carries.
 */
@Singleton
class WearPlayerHandoff @Inject constructor() {

    private var offered: WearHandedPlayer? = null
    private var holder: (() -> WearHandedPlayer?)? = null

    /** The screen leaves its player for the service it is about to start. */
    fun offer(handed: WearHandedPlayer) {
        offered?.takeIf { it.player !== handed.player }?.player?.release()
        offered = handed
    }

    /** Takes the waiting player out of the slot; null when somebody else already has it. */
    fun withdraw(): WearHandedPlayer? = offered.also { offered = null }

    /** The running service says how to take its player back. */
    fun register(giveBack: () -> WearHandedPlayer?) {
        holder = giveBack
    }

    /** A destroyed service must not remove the registration of the instance that followed it. */
    fun unregister(giveBack: () -> WearHandedPlayer?) {
        if (holder === giveBack) {
            holder = null
        }
    }

    /** Takes the player from the running service, which ends itself; null when it has none to give. */
    fun reclaim(): WearHandedPlayer? {
        val giveBack = holder ?: return null
        holder = null
        return giveBack()
    }
}
