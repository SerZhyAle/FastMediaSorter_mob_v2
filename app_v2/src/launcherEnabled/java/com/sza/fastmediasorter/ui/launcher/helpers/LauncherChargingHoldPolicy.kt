package com.sza.fastmediasorter.ui.launcher.helpers

/**
 * S5000: the one place that decides what the "keep screen on while charging" switch changes.
 *
 * Pure and free of Android types so both consumers - the activity's window flag and the view model's
 * on-charge countdown - read one answer, and a test can pin it without a device.
 */
internal object LauncherChargingHoldPolicy {

    /**
     * Whether the desktop window must hold the screen on right now.
     *
     * Deliberately not routed through the global prevent-sleep setting or the power-saving level: the
     * switch is an explicit launcher-scoped choice and a connected charger removes the battery argument
     * those two exist for.
     */
    fun holdsScreen(keepOnWhileCharging: Boolean, charging: Boolean): Boolean =
        keepOnWhileCharging && charging

    /**
     * The on-charge black-out countdown the idle manager should run. The hold keeps the system awake, so
     * the app's own countdown must not turn the screen off behind it: 0 means the desktop never blacks
     * out, which is what the idle manager already reads as "no countdown".
     */
    fun effectiveOnChargeTimeoutSeconds(storedSeconds: Int, keepOnWhileCharging: Boolean): Int =
        if (keepOnWhileCharging) 0 else storedSeconds
}
