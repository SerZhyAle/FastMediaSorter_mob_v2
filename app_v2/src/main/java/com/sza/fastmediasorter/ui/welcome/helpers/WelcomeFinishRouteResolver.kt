package com.sza.fastmediasorter.ui.welcome.helpers

import android.app.Activity
import android.content.Intent
import androidx.core.app.TaskStackBuilder
import com.sza.fastmediasorter.domain.launcher.LauncherModeContract
import com.sza.fastmediasorter.domain.launcher.LauncherPrimaryWindow
import com.sza.fastmediasorter.ui.main.MainActivity
import com.sza.fastmediasorter.ui.settings.SettingsActivity

/** Target screen opened when onboarding finishes. */
enum class WelcomeFinishDestination {
    /** Re-entry from Settings: finish onboarding and return to the caller back stack. */
    RETURN_TO_CALLER,

    /** First-run completion with Resource list chosen (or launcher unavailable in build). */
    MAIN_RESOURCES,

    /** First-run completion with in-app Desktop chosen (or Home screen fallback when HOME role is not offerable). */
    DESKTOP_START_WINDOW,

    /** First-run completion with offerable Home screen chosen: open Settings launcher section to request ROLE_HOME. */
    SETTINGS_LAUNCHER_ROLE,
}

/**
 * Pure routing decision and Activity launch for [com.sza.fastmediasorter.ui.welcome.WelcomeActivity] completion.
 *
 * Kept separate from the Activity so the first-run routing branches are JVM unit-tested and
 * WelcomeActivity stays under detekt's class-size and function-count ceilings.
 */
object WelcomeFinishRouteResolver {
    fun resolve(
        isFirstRunAfterWelcome: Boolean,
        launcherAvailable: Boolean,
        homeRoleOfferable: Boolean,
        primaryWindowChoice: LauncherPrimaryWindow,
    ): WelcomeFinishDestination = when {
        !isFirstRunAfterWelcome -> WelcomeFinishDestination.RETURN_TO_CALLER
        !launcherAvailable -> WelcomeFinishDestination.MAIN_RESOURCES
        primaryWindowChoice == LauncherPrimaryWindow.HOME_SCREEN && homeRoleOfferable ->
            WelcomeFinishDestination.SETTINGS_LAUNCHER_ROLE
        primaryWindowChoice == LauncherPrimaryWindow.HOME_SCREEN ->
            // Mirrors LauncherPrimaryWindowManager.applyChoice fallback where HOME role cannot be offered.
            WelcomeFinishDestination.DESKTOP_START_WINDOW
        primaryWindowChoice == LauncherPrimaryWindow.DESKTOP -> WelcomeFinishDestination.DESKTOP_START_WINDOW
        else -> WelcomeFinishDestination.MAIN_RESOURCES
    }

    fun launch(
        activity: Activity,
        destination: WelcomeFinishDestination,
        launcherModeContract: LauncherModeContract,
    ) {
        when (destination) {
            WelcomeFinishDestination.SETTINGS_LAUNCHER_ROLE -> {
                // S1107: on the HOME-role opt-in path, deep-link Settings to the launcher section over
                // MainActivity so it can auto-request ROLE_HOME from a non-finishing context and Back
                // returns to MainActivity instead of closing the app.
                TaskStackBuilder.create(activity)
                    .addNextIntent(Intent(activity, MainActivity::class.java))
                    .addNextIntent(SettingsActivity.openLauncherSectionIntent(activity))
                    .startActivities()
            }
            WelcomeFinishDestination.DESKTOP_START_WINDOW -> {
                activity.startActivity(
                    launcherModeContract.startWindowIntent(activity)
                        ?: Intent(activity, MainActivity::class.java)
                )
            }
            WelcomeFinishDestination.MAIN_RESOURCES -> {
                activity.startActivity(Intent(activity, MainActivity::class.java))
            }
            WelcomeFinishDestination.RETURN_TO_CALLER -> Unit
        }
    }
}
