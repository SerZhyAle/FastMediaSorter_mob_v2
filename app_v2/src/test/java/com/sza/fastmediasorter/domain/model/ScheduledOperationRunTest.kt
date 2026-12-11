package com.sza.fastmediasorter.domain.model

import com.sza.fastmediasorter.testing.createScheduledOperation
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

/**
 * S4211: the rules a finished run applies to its schedule - what moves the SINCE_LAST marker, and
 * where the next slot lands. Pure functions, so every case is a value in, a value out.
 */
class ScheduledOperationRunTest {

    private lateinit var originalZone: TimeZone

    @Before
    fun pinZone() {
        originalZone = TimeZone.getDefault()
        // A zone with a DST change inside the dates used below, so "03:00 stays 03:00" is a real check.
        TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"))
    }

    @After
    fun restoreZone() {
        TimeZone.setDefault(originalZone)
    }

    private fun at(year: Int, month: Int, day: Int, hour: Int, minute: Int = 0, second: Int = 0): Long =
        Calendar.getInstance().apply {
            clear()
            set(year, month - 1, day, hour, minute, second)
        }.timeInMillis

    private fun hourOf(ms: Long): Int =
        Calendar.getInstance().apply { timeInMillis = ms }.get(Calendar.HOUR_OF_DAY)

    private fun dayOf(ms: Long): Int =
        Calendar.getInstance().apply { timeInMillis = ms }.get(Calendar.DAY_OF_MONTH)

    // --- a time zone change (S5452) ----------------------------------------------------------

    private val berlin: TimeZone = TimeZone.getTimeZone("Europe/Berlin")

    private fun inBerlin(day: Int, hour: Int, minute: Int): Long =
        Calendar.getInstance(berlin).apply {
            clear()
            set(2026, Calendar.DECEMBER, day, hour, minute)
        }.timeInMillis

    private fun savedInBerlin(intervalHours: Int, slot: Long) =
        createScheduledOperation(intervalHours = intervalHours, intervalMinutes = 0, nextRunAt = slot)
            .copy(startTimeHour = 8, startTimeMinute = 41)

    @Test
    fun `a daily slot moves to the configured time of the new zone`() {
        val op = savedInBerlin(intervalHours = 24, slot = inBerlin(10, 8, 41))

        val moved = op.movedFromZone(berlin, now = at(2026, 12, 10, 1))

        assertEquals(at(2026, 12, 10, 8, 41), moved.nextRunAt)
    }

    @Test
    fun `a weekly slot keeps its calendar day in the new zone`() {
        val op = savedInBerlin(intervalHours = 168, slot = inBerlin(14, 8, 41))

        val moved = op.movedFromZone(berlin, now = at(2026, 12, 10, 12))

        assertEquals(at(2026, 12, 14, 8, 41), moved.nextRunAt)
    }

    @Test
    fun `a sub-day grid keeps its wall clock points in the new zone`() {
        val op = savedInBerlin(intervalHours = 6, slot = inBerlin(10, 14, 41))

        val moved = op.movedFromZone(berlin, now = at(2026, 12, 10, 7))

        assertEquals(at(2026, 12, 10, 8, 41), moved.nextRunAt)
    }

    @Test
    fun `a due slot is not moved by a zone change`() {
        val slot = inBerlin(10, 8, 41)
        val op = savedInBerlin(intervalHours = 24, slot = slot)

        val moved = op.movedFromZone(berlin, now = at(2026, 12, 10, 9))

        assertEquals(slot, moved.nextRunAt)
    }

    // --- the marker -------------------------------------------------------------------------

    @Test
    fun `a successful run stamps its start as the marker`() {
        val op = createScheduledOperation(lastRunAt = 100L, lastRunStatus = "OK").copy(lastSuccessAt = 100L)

        val updated = op.afterRun(ScheduledRunOutcome.OK, null, startedAt = 5_000L, finishedAt = 9_000L)

        assertEquals(5_000L, updated.lastSuccessAt)
        assertEquals(9_000L, updated.lastRunAt)
        assertEquals("OK", updated.lastRunStatus)
        assertEquals(5_000L, updated.sinceLastMarkerAt)
    }

    @Test
    fun `a failed run moves the attempt but never the marker`() {
        val op = createScheduledOperation(lastRunAt = 1_500L, lastRunStatus = "OK").copy(lastSuccessAt = 1_000L)

        val updated = op.afterRun(ScheduledRunOutcome.ERROR, "disk full", startedAt = 5_000L, finishedAt = 9_000L)

        assertEquals(1_000L, updated.lastSuccessAt)
        assertEquals(9_000L, updated.lastRunAt)
        assertEquals("ERROR: disk full", updated.lastRunStatus)
        assertEquals(1_000L, updated.sinceLastMarkerAt)
    }

    @Test
    fun `a skipped run keeps the marker and says why`() {
        val op = createScheduledOperation().copy(lastSuccessAt = 1_000L)

        val updated = op.afterRun(ScheduledRunOutcome.SKIPPED, "Target 'PC' is unreachable", 5_000L, 9_000L)

        assertEquals(1_000L, updated.lastSuccessAt)
        assertEquals("SKIPPED: Target 'PC' is unreachable", updated.lastRunStatus)
        assertTrue(ScheduledRunStatus.needsAttention(updated.lastRunStatus))
    }

    @Test
    fun `a never successful schedule has no marker and stays that way after a failure`() {
        val op = createScheduledOperation()

        val updated = op.afterRun(ScheduledRunOutcome.ERROR, "boom", startedAt = 5_000L, finishedAt = 9_000L)

        assertNull(updated.lastSuccessAt)
        assertNull(updated.sinceLastMarkerAt)
    }

    @Test
    fun `a row from before last success existed keeps its OK stamp as the marker`() {
        val legacy = createScheduledOperation(lastRunAt = 2_000L, lastRunStatus = "OK")

        assertEquals(2_000L, legacy.sinceLastMarkerAt)
    }

    @Test
    fun `a legacy row seeds its success stamp before a failing run overwrites the status`() {
        val legacy = createScheduledOperation(lastRunAt = 2_000L, lastRunStatus = "OK")

        val updated = legacy.afterRun(ScheduledRunOutcome.ERROR, "boom", startedAt = 5_000L, finishedAt = 9_000L)

        assertEquals(2_000L, updated.lastSuccessAt)
        assertEquals(2_000L, updated.sinceLastMarkerAt)
    }

    @Test
    fun `a failed attempt is never promoted to a marker by its own status`() {
        val failed = createScheduledOperation(lastRunAt = 2_000L, lastRunStatus = "ERROR: x")

        assertNull(failed.sinceLastMarkerAt)
    }

    @Test
    fun `a marker later than the clock is no window start after the clock was set back`() {
        val op = createScheduledOperation().copy(lastSuccessAt = 9_000L)

        assertNull(op.sinceLastWindowStart(nowMs = 4_000L))
    }

    @Test
    fun `a marker at or before the clock is the window start unchanged`() {
        val op = createScheduledOperation().copy(lastSuccessAt = 4_000L)

        assertEquals(4_000L, op.sinceLastWindowStart(nowMs = 4_000L))
        assertEquals(4_000L, op.sinceLastWindowStart(nowMs = 9_000L))
    }

    @Test
    fun `no marker means no window start at any clock reading`() {
        val op = createScheduledOperation().copy(lastSuccessAt = null, lastRunAt = null, lastRunStatus = null)

        assertNull(op.sinceLastWindowStart(nowMs = 4_000L))
    }

    @Test
    fun `status helper separates the three families`() {
        assertEquals("OK", ScheduledRunStatus.format(ScheduledRunOutcome.OK, "ignored"))
        assertTrue(ScheduledRunStatus.needsAttention("ERROR: x"))
        assertTrue(ScheduledRunStatus.needsAttention("SKIPPED: x"))
        assertTrue(!ScheduledRunStatus.needsAttention("OK"))
        assertTrue(!ScheduledRunStatus.needsAttention(null))
        assertTrue(ScheduledRunStatus.isSkipped("SKIPPED: x"))
        assertTrue(!ScheduledRunStatus.isSkipped("ERROR: x"))
        assertTrue(!ScheduledRunStatus.isSkipped("OK"))
        assertTrue(!ScheduledRunStatus.isSkipped(null))
    }

    // --- the grid ---------------------------------------------------------------------------

    @Test
    fun `daily slot after its own run lands on the same wall clock next day`() {
        val slot = at(2026, 10, 14, 3)
        val op = createScheduledOperation(
            startTimeHour = 3,
            startTimeMinute = 0,
            intervalHours = 24,
            intervalMinutes = 0,
            nextRunAt = slot,
        )
        val finished = slot + 90_000L // the run started late and finished at 03:01:30

        val next = computeNextRunAfter(op, finished)

        assertEquals(at(2026, 10, 15, 3), next)
    }

    @Test
    fun `daily slot keeps 03 00 across the spring DST change`() {
        val slot = at(2026, 3, 7, 3) // the night before New York springs forward
        val op = createScheduledOperation(
            startTimeHour = 3,
            startTimeMinute = 0,
            intervalHours = 24,
            intervalMinutes = 0,
            nextRunAt = slot,
        )

        val next = computeNextRunAfter(op, slot + 60_000L)

        assertEquals(8, dayOf(next))
        assertEquals(3, hourOf(next))
    }

    @Test
    fun `a daily slot in a DST gap keeps its time on the following days`() {
        val fired = at(2026, 3, 8, 3, 30) // 02:30 does not exist on the New York spring-forward night
        val op = createScheduledOperation(
            startTimeHour = 2,
            startTimeMinute = 30,
            intervalHours = 24,
            intervalMinutes = 0,
            nextRunAt = fired,
        )

        val next = computeNextRunAfter(op, fired + 60_000L)

        assertEquals(at(2026, 3, 9, 2, 30), next)
    }

    @Test
    fun `a clock set back across a DST gap keeps the configured time on earlier days`() {
        val slot = at(2026, 3, 10, 2, 30)
        val op = createScheduledOperation(
            startTimeHour = 2,
            startTimeMinute = 30,
            intervalHours = 24,
            intervalMinutes = 0,
            nextRunAt = slot,
        )

        val realigned = op.realignedToClock(at(2026, 3, 6, 12))

        assertEquals(at(2026, 3, 7, 2, 30), realigned.nextRunAt)
    }

    @Test
    fun `a manual run before the slot leaves the slot where it was`() {
        val slot = at(2026, 10, 15, 3)
        val op = createScheduledOperation(
            startTimeHour = 3,
            startTimeMinute = 0,
            intervalHours = 24,
            intervalMinutes = 0,
            nextRunAt = slot,
        )

        val next = computeNextRunAfter(op, at(2026, 10, 14, 18))

        assertEquals(slot, next)
    }

    @Test
    fun `a weekly schedule stays on its weekday however often it is run by hand`() {
        val slot = at(2026, 10, 12, 3) // a Monday
        val op = createScheduledOperation(
            startTimeHour = 3,
            startTimeMinute = 0,
            intervalHours = 168,
            intervalMinutes = 0,
            nextRunAt = slot,
        )
        // Run on Thursday after the slot has passed: the grid must continue from Monday, not Thursday.
        val next = computeNextRunAfter(op, at(2026, 10, 15, 12))

        assertEquals(at(2026, 10, 19, 3), next)
    }

    @Test
    fun `a slot missed by several days jumps to the first future grid point`() {
        val slot = at(2026, 10, 1, 3)
        val op = createScheduledOperation(
            startTimeHour = 3,
            startTimeMinute = 0,
            intervalHours = 24,
            intervalMinutes = 0,
            nextRunAt = slot,
        )

        val next = computeNextRunAfter(op, at(2026, 10, 14, 9))

        assertEquals(at(2026, 10, 15, 3), next)
    }

    @Test
    fun `a schedule with no slot yet takes the configured anchor`() {
        val op = createScheduledOperation(
            startTimeHour = 3,
            startTimeMinute = 30,
            intervalHours = 24,
            intervalMinutes = 0,
            nextRunAt = null,
        )

        val next = computeNextRunAfter(op, at(2026, 10, 14, 9))

        assertEquals(at(2026, 10, 15, 3, 30), next)
    }

    @Test
    fun `a sub-day interval follows the editor preview`() {
        val op = createScheduledOperation(
            startTimeHour = 3,
            startTimeMinute = 0,
            intervalHours = 6,
            intervalMinutes = 0,
            nextRunAt = at(2026, 10, 14, 9),
        )
        val now = at(2026, 10, 14, 9, 5)

        val expected = computeNextRunAt(3, 0, 6, 0, now)

        assertEquals(expected, computeNextRunAfter(op, now))
        assertEquals(at(2026, 10, 14, 15), expected)
    }

    @Test
    fun `a clock set back a day brings the daily slot back with it`() {
        val op = createScheduledOperation(
            startTimeHour = 8,
            startTimeMinute = 39,
            intervalHours = 24,
            intervalMinutes = 0,
            nextRunAt = at(2026, 10, 15, 8, 39),
        )

        val aligned = op.realignedToClock(at(2026, 10, 14, 7, 40))

        assertEquals(at(2026, 10, 14, 8, 39), aligned.nextRunAt)
    }

    @Test
    fun `a clock set forward leaves the overdue slot to run once`() {
        val slot = at(2026, 10, 14, 6, 34)
        val op = createScheduledOperation(
            startTimeHour = 6,
            startTimeMinute = 34,
            intervalHours = 24,
            intervalMinutes = 0,
            nextRunAt = slot,
        )

        assertEquals(slot, op.realignedToClock(at(2026, 10, 14, 7, 35)).nextRunAt)
    }

    @Test
    fun `a weekly slot moved back by the clock stays on its weekday`() {
        val op = createScheduledOperation(
            startTimeHour = 3,
            startTimeMinute = 0,
            intervalHours = 168,
            intervalMinutes = 0,
            nextRunAt = at(2026, 10, 26, 3), // a Monday
        )

        val aligned = op.realignedToClock(at(2026, 10, 8, 12))

        assertEquals(at(2026, 10, 12, 3), aligned.nextRunAt)
    }

    @Test
    fun `a sub-day slot moved back by the clock follows the new day`() {
        val op = createScheduledOperation(
            startTimeHour = 3,
            startTimeMinute = 0,
            intervalHours = 6,
            intervalMinutes = 0,
            nextRunAt = at(2026, 10, 15, 9),
        )

        val aligned = op.realignedToClock(at(2026, 10, 14, 7, 40))

        assertEquals(at(2026, 10, 14, 9), aligned.nextRunAt)
    }

    @Test
    fun `an untouched clock leaves the slot where it was`() {
        val slot = at(2026, 10, 15, 3)
        val op = createScheduledOperation(
            startTimeHour = 3,
            startTimeMinute = 0,
            intervalHours = 168,
            intervalMinutes = 0,
            nextRunAt = slot,
        )

        assertEquals(slot, op.realignedToClock(at(2026, 10, 9, 18)).nextRunAt)
    }

    @Test
    fun `computeNextRunAt returns the anchor when it is still ahead`() {
        val now = at(2026, 10, 14, 1)

        assertEquals(at(2026, 10, 14, 3), computeNextRunAt(3, 0, 24, 0, now))
    }

    @Test
    fun `computeNextRunAt keeps the wall clock across DST for whole days`() {
        val now = at(2026, 3, 7, 9) // after the 03:00 anchor of that day

        val next = computeNextRunAt(3, 0, 24, 0, now)

        assertEquals(8, dayOf(next))
        assertEquals(3, hourOf(next))
    }
}
