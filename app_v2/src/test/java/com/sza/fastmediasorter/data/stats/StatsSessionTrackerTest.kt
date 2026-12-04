package com.sza.fastmediasorter.data.stats

import android.os.SystemClock
import androidx.lifecycle.LifecycleOwner
import com.sza.fastmediasorter.domain.stats.StatsEvent
import com.sza.fastmediasorter.domain.stats.StatsSink
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test

/** USAGE-STATISTICS 0.1 section 4: active time survives orphan stop events and clock anomalies. */
@OptIn(ExperimentalCoroutinesApi::class)
class StatsSessionTrackerTest {

    private val sink = mockk<StatsSink>(relaxed = true)
    private val owner = mockk<LifecycleOwner>()

    @Before
    fun setUp() {
        mockkStatic(SystemClock::class)
    }

    @After
    fun tearDown() {
        unmockkStatic(SystemClock::class)
    }

    @Test
    fun `a stop without a start records nothing`() = runTest {
        every { SystemClock.elapsedRealtime() } returns STOP_MS

        tracker().onStop(owner)
        advanceUntilIdle()

        verify(exactly = 0) { sink.record(any()) }
        coVerify(exactly = 0) { sink.flushNow() }
    }

    @Test
    fun `active time is the monotonic clock delta and is flushed once`() = runTest {
        every { SystemClock.elapsedRealtime() } returnsMany listOf(START_MS, STOP_MS)
        val tracker = tracker()

        tracker.onStart(owner)
        tracker.onStop(owner)
        advanceUntilIdle()

        verify(exactly = 1) { sink.record(StatsEvent.Session(activeMs = STOP_MS - START_MS)) }
        coVerify(exactly = 1) { sink.flushNow() }
    }

    @Test
    fun `a second stop after one start adds nothing`() = runTest {
        every { SystemClock.elapsedRealtime() } returnsMany listOf(START_MS, STOP_MS)
        val tracker = tracker()

        tracker.onStart(owner)
        tracker.onStop(owner)
        tracker.onStop(owner)
        advanceUntilIdle()

        verify(exactly = 1) { sink.record(any()) }
        coVerify(exactly = 1) { sink.flushNow() }
    }

    @Test
    fun `a reading behind the start counts as zero, never as a negative duration`() = runTest {
        every { SystemClock.elapsedRealtime() } returnsMany listOf(STOP_MS, START_MS)
        val tracker = tracker()

        tracker.onStart(owner)
        tracker.onStop(owner)
        advanceUntilIdle()

        verify(exactly = 1) { sink.record(StatsEvent.Session(activeMs = 0L)) }
    }

    private fun TestScope.tracker() = StatsSessionTracker(sink, this)

    private companion object {
        const val START_MS = 1_000L
        const val STOP_MS = 4_500L
    }
}
