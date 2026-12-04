package com.sza.fastmediasorter.ui.main.helpers

import android.app.Activity
import android.content.Intent
import com.sza.fastmediasorter.ui.main.MainActivity
import com.sza.fastmediasorter.ui.settings.SettingsActivity
import com.sza.fastmediasorter.ui.welcome.WelcomeActivity
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MainLaunchForwardManagerTest {
    private val activity = mockk<Activity>(relaxed = true)
    private val redirect = mockk<MainStartWindowRedirectManager>()
    private val targets = mutableListOf<Class<out Activity>>()
    private var consumed = 0

    private fun launchIntent(asksForSettings: Boolean = false): Intent {
        val intent = mockk<Intent>()
        every { intent.getBooleanExtra(MainActivity.EXTRA_RETURN_TO_SETTINGS, false) } returns asksForSettings
        return intent
    }

    private fun manager(welcomeDismissed: Boolean, returnPending: Boolean) = MainLaunchForwardManager(
        isWelcomeDismissed = { welcomeDismissed },
        consumeReturnToSettings = {
            consumed++
            returnPending
        },
        startWindowRedirect = redirect,
        intentTo = { _, target ->
            targets += target
            mockk()
        },
    )

    @Test
    fun `first run goes to welcome and leaves the pending return untouched`() {
        assertTrue(manager(false, true).forwardIfRequested(activity, launchIntent(), null))

        assertEquals(listOf<Class<out Activity>>(WelcomeActivity::class.java), targets)
        assertEquals(0, consumed)
        verify { activity.finish() }
        verify(exactly = 0) { redirect.redirectIfRequested(any(), any(), any(), any()) }
    }

    @Test
    fun `pending return to settings forwards before the desktop redirect is asked`() {
        assertTrue(manager(true, true).forwardIfRequested(activity, launchIntent(), null))

        assertEquals(listOf<Class<out Activity>>(SettingsActivity::class.java), targets)
        verify { activity.finish() }
        verify(exactly = 0) { redirect.redirectIfRequested(any(), any(), any(), any()) }
    }

    @Test
    fun `an intent that asks for settings keeps the stored flag and the main window`() {
        val intent = launchIntent(asksForSettings = true)
        every { redirect.redirectIfRequested(activity, intent, null, true) } returns false

        assertFalse(manager(true, true).forwardIfRequested(activity, intent, null))

        assertEquals(0, consumed)
        verify(exactly = 0) { activity.finish() }
    }

    @Test
    fun `ordinary launch answers with the desktop redirect`() {
        val intent = launchIntent()
        every { redirect.redirectIfRequested(activity, intent, null, false) } returns true

        assertTrue(manager(true, false).forwardIfRequested(activity, intent, null))

        assertTrue(targets.isEmpty())
    }
}
