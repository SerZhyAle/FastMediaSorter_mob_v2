package com.sza.fastmediasorter.wear.ui.apps.sos

import android.content.Context

/**
 * Keeps the owner's alarm volume on disk while the siren holds the channel raised.
 *
 * A process killed under the siren runs no [SosSoundGenerator.stop], so a value held in memory alone is
 * lost and the channel stays at full volume. The next start of the process reads the note back.
 */
internal class SosAlarmVolumeMemo(context: Context) {

    /** [baseline] is the owner's own volume, [raisedTo] the value the siren left on the channel. */
    data class Raise(val baseline: Int, val raisedTo: Int)

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun read(): Raise? {
        val parts = prefs.getString(KEY_RAISE, null)?.split(SEPARATOR)?.mapNotNull(String::toIntOrNull)
        return parts?.takeIf { it.size == 2 }?.let { (baseline, raisedTo) -> Raise(baseline, raisedTo) }
    }

    fun write(raise: Raise) {
        prefs.edit().putString(KEY_RAISE, "${raise.baseline}$SEPARATOR${raise.raisedTo}").apply()
    }

    fun clear() {
        prefs.edit().putString(KEY_RAISE, null).apply()
    }

    private companion object {
        const val PREFS_NAME = "wear_sos_alarm_volume"
        const val KEY_RAISE = "raise"
        const val SEPARATOR = ":"
    }
}
