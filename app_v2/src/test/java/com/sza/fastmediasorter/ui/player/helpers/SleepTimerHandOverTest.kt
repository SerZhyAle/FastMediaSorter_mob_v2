package com.sza.fastmediasorter.ui.player.helpers

import android.content.Context
import android.widget.ImageView
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.media3.common.Player
import androidx.test.core.app.ApplicationProvider
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.time.Duration

/** Rotating the player builds a new manager over the new layout; the countdown must move with it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SleepTimerHandOverTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val player = mockk<Player>(relaxed = true)

    private fun manager(badge: TextView = TextView(context)) =
        SleepTimerManager(ImageView(context).apply { isVisible = false }, badge) { player }

    @Test
    fun `a running countdown goes on in the new layout and only there`() {
        val old = manager()
        val badge = TextView(context).apply { isVisible = false }
        val next = manager(badge)
        old.startSleepTimer(30)
        ShadowLooper.shadowMainLooper().idleFor(Duration.ofMinutes(10))

        old.handOverTo(next)

        assertFalse(old.isSleepTimerActive)
        assertTrue(next.isSleepTimerActive)
        assertEquals(20, next.remainingMinutes)
        assertTrue(badge.isVisible)
    }

    @Test
    fun `the moved countdown still pauses the player`() {
        val old = manager()
        val next = manager()
        old.startSleepTimer(15)
        old.handOverTo(next)

        ShadowLooper.shadowMainLooper().idleFor(Duration.ofMinutes(16))

        verify { player.pause() }
        assertFalse(next.isSleepTimerActive)
    }

    @Test
    fun `nothing starts when no countdown was running`() {
        val next = manager()

        manager().handOverTo(next)

        assertFalse(next.isSleepTimerActive)
    }
}
