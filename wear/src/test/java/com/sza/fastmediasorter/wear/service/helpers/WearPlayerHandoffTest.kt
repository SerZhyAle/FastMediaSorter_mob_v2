package com.sza.fastmediasorter.wear.service.helpers

import androidx.media3.exoplayer.ExoPlayer
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class WearPlayerHandoffTest {

    private val handoff = WearPlayerHandoff()

    private fun handed(player: ExoPlayer = mockk(relaxed = true)) = WearHandedPlayer(player, 0L, null)

    @Test
    fun `an offered player goes to the first caller only`() {
        val offer = handed()
        handoff.offer(offer)

        assertSame(offer, handoff.withdraw())
        assertNull(handoff.withdraw())
    }

    @Test
    fun `a newer offer releases the player nobody took`() {
        val stale = handed()
        val fresh = handed()
        handoff.offer(stale)
        handoff.offer(fresh)

        verify(exactly = 1) { stale.player.release() }
        verify(exactly = 0) { fresh.player.release() }
        assertSame(fresh, handoff.withdraw())
    }

    @Test
    fun `the service gives its player back once`() {
        val running = handed()
        handoff.register { running }

        assertSame(running, handoff.reclaim())
        assertNull(handoff.reclaim())
    }

    @Test
    fun `a destroyed service leaves the next registration alone`() {
        val running = handed()
        val old: () -> WearHandedPlayer? = { null }
        handoff.register(old)
        handoff.register { running }
        handoff.unregister(old)

        assertSame(running, handoff.reclaim())
    }
}
