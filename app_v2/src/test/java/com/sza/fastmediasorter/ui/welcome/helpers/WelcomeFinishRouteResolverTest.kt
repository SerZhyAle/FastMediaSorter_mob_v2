package com.sza.fastmediasorter.ui.welcome.helpers

import com.sza.fastmediasorter.domain.launcher.LauncherPrimaryWindow
import org.junit.Assert.assertEquals
import org.junit.Test

class WelcomeFinishRouteResolverTest {

    @Test
    fun `first run with resource manager lands directly on main resources`() {
        val result = WelcomeFinishRouteResolver.resolve(
            isFirstRunAfterWelcome = true,
            launcherAvailable = true,
            homeRoleOfferable = true,
            primaryWindowChoice = LauncherPrimaryWindow.RESOURCE_MANAGER,
        )

        assertEquals(WelcomeFinishDestination.MAIN_RESOURCES, result)
    }

    @Test
    fun `first run with desktop lands on desktop start window`() {
        val result = WelcomeFinishRouteResolver.resolve(
            isFirstRunAfterWelcome = true,
            launcherAvailable = true,
            homeRoleOfferable = true,
            primaryWindowChoice = LauncherPrimaryWindow.DESKTOP,
        )

        assertEquals(WelcomeFinishDestination.DESKTOP_START_WINDOW, result)
    }

    @Test
    fun `first run with offerable home screen opens settings launcher role handoff`() {
        val result = WelcomeFinishRouteResolver.resolve(
            isFirstRunAfterWelcome = true,
            launcherAvailable = true,
            homeRoleOfferable = true,
            primaryWindowChoice = LauncherPrimaryWindow.HOME_SCREEN,
        )

        assertEquals(WelcomeFinishDestination.SETTINGS_LAUNCHER_ROLE, result)
    }

    @Test
    fun `first run with non-offerable home screen falls back to desktop start window`() {
        val result = WelcomeFinishRouteResolver.resolve(
            isFirstRunAfterWelcome = true,
            launcherAvailable = true,
            homeRoleOfferable = false,
            primaryWindowChoice = LauncherPrimaryWindow.HOME_SCREEN,
        )

        assertEquals(WelcomeFinishDestination.DESKTOP_START_WINDOW, result)
    }

    @Test
    fun `first run without launcher support always lands on main resources`() {
        for (choice in LauncherPrimaryWindow.entries) {
            val result = WelcomeFinishRouteResolver.resolve(
                isFirstRunAfterWelcome = true,
                launcherAvailable = false,
                homeRoleOfferable = true,
                primaryWindowChoice = choice,
            )

            assertEquals(WelcomeFinishDestination.MAIN_RESOURCES, result)
        }
    }

    @Test
    fun `re-entry from settings always returns to caller`() {
        for (choice in LauncherPrimaryWindow.entries) {
            val result = WelcomeFinishRouteResolver.resolve(
                isFirstRunAfterWelcome = false,
                launcherAvailable = true,
                homeRoleOfferable = true,
                primaryWindowChoice = choice,
            )

            assertEquals(WelcomeFinishDestination.RETURN_TO_CALLER, result)
        }
    }
}
