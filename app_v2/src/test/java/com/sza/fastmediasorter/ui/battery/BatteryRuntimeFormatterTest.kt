package com.sza.fastmediasorter.ui.battery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Locale

/**
 * S5265: unit tests for [BatteryRuntimeFormatter] duration, drain rate, health, and watch staleness.
 */
class BatteryRuntimeFormatterTest {

    @Test
    fun `formatDuration formats unavailable, under minute, minutes, and hours-minutes`() {
        assertEquals(FormattedDuration.Unavailable, BatteryRuntimeFormatter.formatDuration(null))
        assertEquals(FormattedDuration.Unavailable, BatteryRuntimeFormatter.formatDuration(0L))
        assertEquals(FormattedDuration.UnderOneMinute, BatteryRuntimeFormatter.formatDuration(35_000L))
        assertEquals(FormattedDuration.Minutes(42L), BatteryRuntimeFormatter.formatDuration(42L * 60_000L))
        assertEquals(
            FormattedDuration.HoursMinutes(3L, 15L),
            BatteryRuntimeFormatter.formatDuration((3L * 60L + 15L) * 60_000L)
        )
    }

    @Test
    fun `drain rate, current, and power helpers filter invalid values`() {
        assertNull(BatteryRuntimeFormatter.formatPercentPerHour(null))
        assertNull(BatteryRuntimeFormatter.formatPercentPerHour(0.0))
        assertEquals("14.3", BatteryRuntimeFormatter.formatPercentPerHour(14.34, Locale.US))

        assertNull(BatteryRuntimeFormatter.formatCurrentMa(0))
        assertEquals(420, BatteryRuntimeFormatter.formatCurrentMa(-420_000))

        assertNull(BatteryRuntimeFormatter.formatPowerWatts(-1.0))
        assertEquals("2.6", BatteryRuntimeFormatter.formatPowerWatts(2.58, Locale.US))
    }

    @Test
    fun `formatHealth rounds temperature and formats voltage`() {
        assertNull(BatteryRuntimeFormatter.formatHealth(null, 3900))
        assertNull(BatteryRuntimeFormatter.formatHealth(315, 0))
        assertEquals(
            FormattedHealth(celsiusText = "31.5", voltsText = "3.92"),
            BatteryRuntimeFormatter.formatHealth(315, 3920, Locale.US)
        )
    }

    @Test
    fun `classifyWatchFreshness distinguishes missing, just now, recent, and stale`() {
        val now = 10_000_000L
        assertEquals(WatchReportFreshness.MISSING, BatteryRuntimeFormatter.classifyWatchFreshness(null, now))
        assertEquals(
            WatchReportFreshness.JUST_NOW,
            BatteryRuntimeFormatter.classifyWatchFreshness(now - 20_000L, now)
        )
        assertEquals(
            WatchReportFreshness.RECENT_MINUTES,
            BatteryRuntimeFormatter.classifyWatchFreshness(now - 10L * 60_000L, now)
        )
        assertEquals(
            WatchReportFreshness.STALE,
            BatteryRuntimeFormatter.classifyWatchFreshness(now - 61L * 60_000L, now)
        )
    }
}
