package com.sza.fastmediasorter.ui.welcome

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WelcomeStateStoreTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences(WelcomeStateStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    @Test
    fun `fresh preferences report NOT_COMPLETED`() {
        val state = WelcomeStateStore.readState(context)

        assertEquals(WelcomeCompletionState.NOT_COMPLETED, state)
        assertFalse(state.isDismissed)
    }

    @Test
    fun `legacy welcome_completed boolean without state key reports COMPLETED`() {
        context.getSharedPreferences(WelcomeStateStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(WelcomeStateStore.KEY_WELCOME_COMPLETED, true)
            .commit()

        val state = WelcomeStateStore.readState(context)

        assertEquals(WelcomeCompletionState.COMPLETED, state)
        assertTrue(state.isDismissed)
    }

    @Test
    fun `markSkipped persists SKIPPED state and completed mirror`() {
        WelcomeStateStore.markSkipped(context)

        val prefs = context.getSharedPreferences(WelcomeStateStore.PREFS_NAME, Context.MODE_PRIVATE)
        val state = WelcomeStateStore.readState(context)

        assertEquals(WelcomeCompletionState.SKIPPED, state)
        assertEquals(
            WelcomeCompletionState.SKIPPED.storageValue,
            prefs.getString(WelcomeStateStore.KEY_WELCOME_STATE, null)
        )
        assertTrue(prefs.getBoolean(WelcomeStateStore.KEY_WELCOME_COMPLETED, false))
        assertTrue(state.isDismissed)
    }

    @Test
    fun `markCompleted after markSkipped transitions state to COMPLETED`() {
        WelcomeStateStore.markSkipped(context)
        WelcomeStateStore.markCompleted(context)

        val prefs = context.getSharedPreferences(WelcomeStateStore.PREFS_NAME, Context.MODE_PRIVATE)
        val state = WelcomeStateStore.readState(context)

        assertEquals(WelcomeCompletionState.COMPLETED, state)
        assertEquals(
            WelcomeCompletionState.COMPLETED.storageValue,
            prefs.getString(WelcomeStateStore.KEY_WELCOME_STATE, null)
        )
        assertTrue(prefs.getBoolean(WelcomeStateStore.KEY_WELCOME_COMPLETED, false))
    }

    @Test
    fun `cleared or interrupted preferences remain NOT_COMPLETED`() {
        WelcomeStateStore.markSkipped(context)
        context.getSharedPreferences(WelcomeStateStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()

        val state = WelcomeStateStore.readState(context)

        assertEquals(WelcomeCompletionState.NOT_COMPLETED, state)
        assertFalse(state.isDismissed)
    }
}
