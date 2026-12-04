package com.sza.fastmediasorter.wear.ui.apps.waterflashlight

import android.view.KeyEvent

/**
 * Decides whether an input on the water flashlight is the owner leaving or water pressing.
 *
 * S2516 let any key release end the light, because no per-model keycode had been measured and being
 * unable to leave was judged the worse failure. Water takes that rule: the system back gesture on a
 * wet glass reaches the app as a single back, and a button squeezed by a swimming stroke as a single
 * short press, so one event cannot be told from the owner's. Two shapes can be:
 *
 * - a key HELD for at least [EXIT_HOLD_MS] by the caller's clock, for a watch whose button reaches the
 *   app at all. The platform's own long-press verdict is deliberately not read: its timeout is shorter
 *   than [EXIT_HOLD_MS], and a hold the wet wrist can produce is what the threshold exists to refuse
 *   (`INPUT-PARITY` section 3.3 pins 1500 ms);
 * - a STREAK of [STREAK_PRESSES_TO_LEAVE] single hardware events inside [STREAK_WINDOW_MS] - identified
 *   hardware backs, or key releases whose press never arrived.
 *
 * S4930: `INPUT-PARITY` 0.9 item K.3 counts a Back only when the delivery identifies a hardware event
 * ([isIdentifiedHardwareKey]). On a watch whose physical buttons are reserved by the system (measured
 * on the Galaxy Watch 7, 2026-09-23 and 2026-11-25), the user leaves through a system button, which
 * stops the activity while the display stays interactive ([isSystemButtonLeave]).
 *
 * The keycode carries no meaning of its own, so no watch model is assumed. The clock is the caller's:
 * every entry point takes the current time, so the rules are testable without a device.
 */
class WaterFlashlightExitGate {

    private var pressedKeyCode: Long? = null
    private var pressedAtMs = 0L
    private var streakPresses = 0
    private var streakStartMs = 0L

    /**
     * A key going down. While a key is held the platform repeats this event, so only the first one
     * starts the clock - re-stamping on every repeat would make a held key look freshly pressed and no
     * hold could ever reach the threshold.
     */
    fun onKeyDown(keyCode: Long, nowMs: Long) {
        if (pressedKeyCode != keyCode) {
            pressedKeyCode = keyCode
            pressedAtMs = nowMs
        }
    }

    /** True when this release is a deliberate exit. */
    fun onKeyUp(keyCode: Long, nowMs: Long): Boolean {
        val pressedAt = pressedAtMs.takeIf { pressedKeyCode == keyCode }
        pressedKeyCode = null
        if (pressedAt != null) {
            streakPresses = 0
            return nowMs - pressedAt >= EXIT_HOLD_MS
        }
        return countStreakPress(nowMs)
    }

    /**
     * An identified hardware back release - one event per press, counted towards the streak.
     * True when it completes one.
     */
    fun onBack(nowMs: Long): Boolean = countStreakPress(nowMs)

    private fun countStreakPress(nowMs: Long): Boolean {
        if (streakPresses == 0 || nowMs - streakStartMs > STREAK_WINDOW_MS) {
            streakStartMs = nowMs
            streakPresses = 0
        }
        streakPresses++
        val complete = streakPresses >= STREAK_PRESSES_TO_LEAVE
        // A completed streak is spent: a fourth back arriving before the screen is gone must start a
        // new one, or it would leave a second time and take the screen underneath with it.
        if (complete) {
            streakPresses = 0
        }
        return complete
    }

    companion object {
        const val EXIT_HOLD_MS = 1500L
        const val STREAK_WINDOW_MS = 2000L
        const val STREAK_PRESSES_TO_LEAVE = 3

        /**
         * `INPUT-PARITY` 0.9 K.3 counts a physical Back only for an identified hardware event. A missing
         * device, the virtual keyboard that gesture and on-screen navigation inject through, and a
         * capacitive key drawn on the glass are not identified - wet glass can raise any of them.
         */
        fun isIdentifiedHardwareKey(deviceIsVirtual: Boolean?, flags: Int): Boolean =
            deviceIsVirtual == false && flags and KeyEvent.FLAG_VIRTUAL_HARD_KEY == 0

        /**
         * S4930: true when `ON_STOP` comes from the user leaving the activity by a system button
         * (Home or Recents) rather than from a palm cover, screen-off or configuration change.
         */
        fun isSystemButtonLeave(isInteractive: Boolean, isChangingConfigurations: Boolean): Boolean =
            isInteractive && !isChangingConfigurations
    }
}
