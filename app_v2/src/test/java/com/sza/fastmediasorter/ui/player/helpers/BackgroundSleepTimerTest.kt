package com.sza.fastmediasorter.ui.player.helpers

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.time.Duration

/** Closing the player while music plays on must not lose the sleep timer. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BackgroundSleepTimerTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private var pauses = 0
    private val timer = BackgroundSleepTimer { pauses++ }

    private fun passMinutes(minutes: Long) = ShadowLooper.shadowMainLooper().idleFor(Duration.ofMinutes(minutes))

    @Test
    fun `playback is paused when the time is up`() {
        timer.park(context, Duration.ofMinutes(15).toMillis())

        passMinutes(14)
        assertEquals(0, pauses)
        passMinutes(2)

        assertEquals(1, pauses)
        assertNull(timer.takeBack())
    }

    @Test
    fun `the next player screen takes the rest of the time`() {
        timer.park(context, Duration.ofMinutes(15).toMillis())
        passMinutes(5)

        assertEquals(Duration.ofMinutes(10).toMillis(), timer.takeBack())
        passMinutes(20)

        assertEquals(0, pauses)
    }

    @Test
    fun `nothing is handed out when no timer was parked`() {
        assertNull(timer.takeBack())
    }
}
