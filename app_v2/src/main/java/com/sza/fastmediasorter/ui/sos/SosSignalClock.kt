package com.sza.fastmediasorter.ui.sos

import android.os.SystemClock
import com.sza.fastmediasorter.domain.model.sos.SosMorseCadence
import javax.inject.Inject
import javax.inject.Singleton

/**
 * S5141: the one phase both halves of the distress signal read, so the siren and the strobe stay in step
 * even when one of them joins a signal that is already running (contract SOS-SIGNAL rule 2).
 *
 * The origin is monotonic and set by the first output that asks for it. While the siren plays, every
 * read re-anchors the origin from the speaker's own playback position: the audio hardware and the
 * system clock drift apart over a half-hour signal, and the listener hears the speaker, so the light
 * follows it. When the siren stops, the origin it left keeps the light in the same phase.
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

    /** The signal has ended on this device; the next one starts its own cycle. */
    fun reset() {
        audioPosition = null
        originMs = null
    }
}
