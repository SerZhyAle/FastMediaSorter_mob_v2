package com.sza.fastmediasorter.wear.ui.battery

import com.sza.fastmediasorter.wear.domain.model.PhoneBatteryReport
import com.sza.fastmediasorter.wear.domain.repository.WearPhoneBatteryRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WearBatteryStatusFormatterTest {

    private val hm: (Long, Long) -> String = { h, m -> "${h}h ${m}m" }
    private val minOnly: (Long) -> String = { m -> "${m}m" }

    @Test
    fun `formatDuration formats sub-minute, minute-only, and hour-minute values`() {
        assertNull(WearBatteryStatusFormatter.formatDuration(null, hm, minOnly, "<1m"))
        assertNull(WearBatteryStatusFormatter.formatDuration(0L, hm, minOnly, "<1m"))
        assertEquals("<1m", WearBatteryStatusFormatter.formatDuration(30_000L, hm, minOnly, "<1m"))
        assertEquals("45m", WearBatteryStatusFormatter.formatDuration(45 * 60_000L, hm, minOnly, "<1m"))
        assertEquals("2h 15m", WearBatteryStatusFormatter.formatDuration(135 * 60_000L, hm, minOnly, "<1m"))
    }

    @Test
    fun `formatDrainPercentPerHour formats finite positive rates`() {
        assertNull(WearBatteryStatusFormatter.formatDrainPercentPerHour(null))
        assertNull(WearBatteryStatusFormatter.formatDrainPercentPerHour(0.0))
        assertNull(WearBatteryStatusFormatter.formatDrainPercentPerHour(Double.NaN))
        assertEquals("14.3 %/h", WearBatteryStatusFormatter.formatDrainPercentPerHour(14.32))
    }

    @Test
    fun `currentMilliamps normalizes milliamps and microamps`() {
        assertNull(WearBatteryStatusFormatter.currentMilliamps(null))
        assertNull(WearBatteryStatusFormatter.currentMilliamps(0))
        assertEquals(420, WearBatteryStatusFormatter.currentMilliamps(-420))
        assertEquals(420, WearBatteryStatusFormatter.currentMilliamps(-420_000))
    }

    @Test
    fun `isPhoneStale honors the one-hour staleness boundary`() {
        val report = PhoneBatteryReport(percent = 50, isCharging = false, timestampMs = 1_000_000L)

        assertFalse(
            WearBatteryStatusFormatter.isPhoneStale(
                report,
                1_000_000L + WearPhoneBatteryRepository.STALE_AFTER_MS
            )
        )
        assertTrue(
            WearBatteryStatusFormatter.isPhoneStale(
                report,
                1_000_000L + WearPhoneBatteryRepository.STALE_AFTER_MS + 1L
            )
        )
    }
}
