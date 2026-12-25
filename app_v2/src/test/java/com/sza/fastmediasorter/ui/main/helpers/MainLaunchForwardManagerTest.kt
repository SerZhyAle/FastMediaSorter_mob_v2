package com.sza.fastmediasorter.ui.main.helpers

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import com.sza.fastmediasorter.ui.main.MainActivity
import com.sza.fastmediasorter.ui.settings.SettingsActivity
import com.sza.fastmediasorter.ui.welcome.WelcomeActivity
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class MainLaunchForwardManagerTest {
    private val activity = mockk<Activity>(relaxed = true)
    private val redirect = mockk<MainStartWindowRedirectManager>()
    private val targets = mutableListOf<Class<out Activity>>()
    private var consumed = 0

    @Before
    fun setUp() {
        every { activity.isTaskRoot } returns true
    }

    private fun launchIntent(asksForSettings: Boolean = false, action: String = Intent.ACTION_MAIN): Intent {
        val intent = mockk<Intent>()
        every { intent.getBooleanExtra(MainActivity.EXTRA_RETURN_TO_SETTINGS, false) } returns asksForSettings
        every { intent.action } returns action
        every { intent.data } returns null
        every { intent.extras } returns null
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

    @Test
    fun `icon launch over an open task finishes and stacks nothing`() {
        every { activity.isTaskRoot } returns false

        assertTrue(manager(true, false).forwardIfRequested(activity, launchIntent(), null))

        assertTrue(targets.isEmpty())
        verify { activity.finish() }
        verify(exactly = 0) { activity.startActivity(any()) }
        verify(exactly = 0) { redirect.redirectIfRequested(any(), any(), any(), any()) }
    }

    @Test
    fun `restart over an open task still returns to settings`() {
        every { activity.isTaskRoot } returns false

        assertTrue(manager(true, true).forwardIfRequested(activity, launchIntent(), null))

        assertEquals(listOf<Class<out Activity>>(SettingsActivity::class.java), targets)
        verify { activity.startActivity(any()) }
        verify { activity.finish() }
    }

    @Test
    fun `launch with its own destination over an open task keeps the main window`() {
        val intent = launchIntent(action = MainActivity.ACTION_OPEN_FAVORITES)
        every { activity.isTaskRoot } returns false
        every { redirect.redirectIfRequested(activity, intent, null, false) } returns false

        assertFalse(manager(true, false).forwardIfRequested(activity, intent, null))

        verify(exactly = 0) { activity.finish() }
    }

    @Test
    fun `main window recreated above another screen is kept`() {
        val intent = launchIntent()
        val savedState = mockk<Bundle>()
        every { activity.isTaskRoot } returns false
        every { redirect.redirectIfRequested(activity, intent, savedState, false) } returns false

        assertFalse(manager(true, false).forwardIfRequested(activity, intent, savedState))

        verify(exactly = 0) { activity.finish() }
    }
}
