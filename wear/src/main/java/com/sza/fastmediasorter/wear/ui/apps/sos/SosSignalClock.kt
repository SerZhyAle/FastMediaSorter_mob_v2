package com.sza.fastmediasorter.wear.ui.apps.sos

import android.os.SystemClock
import com.sza.fastmediasorter.wear.domain.model.SosMorseCadence
import javax.inject.Inject
import javax.inject.Singleton

/**
 * S5141: the one phase the watch siren and the flashing display both read, so they stay in step even
 * when one of them joins a signal that is already running (contract SOS-SIGNAL rule 2). The phone keeps
 * its own copy; the two modules share no source.
 *
 * The origin is monotonic and set by the first output that asks for it. While the siren plays, every
 * read re-anchors the origin from the speaker's own playback position, so the display follows what is
 * heard rather than drifting from it over a long signal.
 *
 * Main thread only, like both of its callers.
 */
@Singleton
class SosSignalClock @Inject constructor() {

    private var originMs: Long? = null
    private var audioPosition: (() -> Long?)? = null

    /** The position inside the signal, counted from the start of the first dot; starts the clock if idle. */
    fun positionMs(): Long {
        val now = SystemClock.elapsedRealtime()
        audioPosition?.invoke()?.let { fromSpeaker -> originMs = now - fromSpeaker }
        val origin = originMs ?: now.also { originMs = it }
        return Math.floorMod(now - origin, SosMorseCadence.cycleMs)
    }

    /** [source] answers the speaker's position in the cycle, or null when it cannot be read. */
    fun attachAudio(source: () -> Long?) {
        audioPosition = source
    }

    fun detachAudio() {
        audioPosition = null
    }

    /** The signal has ended on this watch; the next one starts its own cycle. */
    fun reset() {
        audioPosition = null
        originMs = null
    }
}
