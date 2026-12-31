package com.sza.fastmediasorter.ui.main.helpers

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import com.sza.fastmediasorter.ui.main.MainActivity
import com.sza.fastmediasorter.ui.settings.SettingsActivity
import com.sza.fastmediasorter.ui.welcome.WelcomeActivity

/**
 * S5223: the main-window launches that show nothing of their own - the first run, the return to
 * Settings after a language restart, an icon launch over a task that is already open and the desktop
 * start window. Answered before the main layout is inflated, because that work was thrown away with
 * the instance that did it.
 */
class MainLaunchForwardManager(
    private val isWelcomeDismissed: () -> Boolean,
    private val consumeReturnToSettings: () -> Boolean,
    private val startWindowRedirect: MainStartWindowRedirectManager,
    private val intentTo: (Activity, Class<out Activity>) -> Intent = { from, target -> Intent(from, target) },
) {
    /** True when [activity] is finishing: another screen was started, or the one below it shows again. */
    fun forwardIfRequested(activity: Activity, intent: Intent?, savedInstanceState: Bundle?): Boolean {
        val returnToSettingsRequested = asksForSettings(intent)
        val ownDestination = when {
            !isWelcomeDismissed() -> WelcomeActivity::class.java
            // An intent that already asks for Settings is routed by the main window itself, and the
            // stored flag is left for the launch it was written for.
            !returnToSettingsRequested && consumeReturnToSettings() -> SettingsActivity::class.java
            else -> null
        }
        if (ownDestination == null && !isRepeatedIconLaunch(activity, intent, savedInstanceState)) {
            return startWindowRedirect
                .redirectIfRequested(activity, intent, savedInstanceState, returnToSettingsRequested)
        }
        ownDestination?.let { activity.startActivity(intentTo(activity, it)) }
        activity.finish()
        return true
    }

    /**
     * A task first opened from a widget, a notification or the Start menu has a root intent the app icon
     * does not match, so Android answers every icon tap with one more main window on top of it instead of
     * bringing the task forward. Each of those used to leave another live desktop behind. The restart
     * after a settings change arrives as the same launch, which is why its answer is taken first.
     */
    private fun isRepeatedIconLaunch(activity: Activity, intent: Intent?, savedInstanceState: Bundle?): Boolean =
        !activity.isTaskRoot && MainStartWindowRedirectManager.isPlainIconLaunch(intent, savedInstanceState)

    companion object {
        /** Whether this launch asks the main window to put Settings back on top of itself. */
        fun asksForSettings(intent: Intent?): Boolean =
            intent?.getBooleanExtra(MainActivity.EXTRA_RETURN_TO_SETTINGS, false) == true
    }
}
