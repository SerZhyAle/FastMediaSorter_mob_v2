package com.sza.fastmediasorter.wear.domain.tourist

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class WearHikingReadingCalculatorTest {

    @Test
    fun `the sun without a stored position has no value`() {
        assertEquals(WearHikingReadingValue.NoFix, WearHikingReadingCalculator.sun(null, at(12), KYIV))
    }

    @Test
    fun `midsummer in Svalbard is a polar day`() {
        val value = WearHikingReadingCalculator.sun(fixAt(SVALBARD_LAT, SVALBARD_LON), at(12), KYIV)

        assertEquals(WearHikingReadingValue.SunPolar(isPolarDay = true), value)
    }

    @Test
    fun `midwinter in Svalbard is a polar night`() {
        val now = ZonedDateTime.of(2026, 12, 21, 12, 0, 0, 0, KYIV).toInstant().toEpochMilli()

        val value = WearHikingReadingCalculator.sun(fixAt(SVALBARD_LAT, SVALBARD_LON), now, KYIV)

        assertEquals(WearHikingReadingValue.SunPolar(isPolarDay = false), value)
    }

    @Test
    fun `before sunrise the next event is today's sunrise`() {
        val now = at(2)

        val value = WearHikingReadingCalculator.sun(fixAt(ODESA_LAT, ODESA_LON), now, KYIV)

        val event = value as WearHikingReadingValue.SunEvent
        assertEquals(false, event.isSunset)
        assertTrue(event.atMillis in now..at(8))
    }

    @Test
    fun `at midday the next event is today's sunset`() {
        val now = at(12)

        val value = WearHikingReadingCalculator.sun(fixAt(ODESA_LAT, ODESA_LON), now, KYIV)

        val event = value as WearHikingReadingValue.SunEvent
        assertEquals(true, event.isSunset)
        assertTrue(event.atMillis in now..at(23))
    }

    @Test
    fun `after sunset the next event is tomorrow's sunrise`() {
        val now = at(23)

        val value = WearHikingReadingCalculator.sun(fixAt(ODESA_LAT, ODESA_LON), now, KYIV)

        val event = value as WearHikingReadingValue.SunEvent
        assertEquals(false, event.isSunset)
        assertTrue(event.atMillis > now)
    }

    @Test
    fun `a watch without a barometer reads unavailable`() {
        val value = WearHikingReadingCalculator.pressure(
            hasSensor = false,
            latest = WearPressureSample(T0, 1010f),
            trend = WearPressureTrendResult.Accumulating,
        )

        assertEquals(WearHikingReadingValue.Unavailable, value)
    }

    @Test
    fun `a barometer without a sample yet has no value`() {
        val value = WearHikingReadingCalculator.pressure(true, null, WearPressureTrendResult.Accumulating)

        assertEquals(WearHikingReadingValue.NoFix, value)
    }

    @Test
    fun `the trend is carried only once it is ready`() {
        val sample = WearPressureSample(T0, 1010f)
        val ready = WearPressureTrendResult.Ready(WearPressureTrend.FALLING, deltaHpa = -2f)

        val accumulating = WearHikingReadingCalculator.pressure(true, sample, WearPressureTrendResult.Accumulating)
        val withTrend = WearHikingReadingCalculator.pressure(true, sample, ready)

        assertNull((accumulating as WearHikingReadingValue.Pressure).trend)
        assertEquals(WearPressureTrend.FALLING, (withTrend as WearHikingReadingValue.Pressure).trend)
    }

    @Test
    fun `a fresh fix anchors the barometric altitude`() {
        val fix = WearHikingFix(ODESA_LAT, ODESA_LON, elevationMeters = 100.0, pressureHpa = SEA_HPA, atMillis = T0)

        val same = WearHikingReadingCalculator.altitude(fix, SEA_HPA, T0 + HOUR_MS)
        val lower = WearHikingReadingCalculator.altitude(fix, SEA_HPA - 10f, T0 + HOUR_MS)

        assertEquals(WearHikingReadingValue.Altitude(100.0, approximate = false), same)
        assertTrue((lower as WearHikingReadingValue.Altitude).metres > 100.0)
        assertEquals(false, lower.approximate)
    }

    @Test
    fun `an old fix makes the altitude approximate`() {
        val fix = WearHikingFix(ODESA_LAT, ODESA_LON, elevationMeters = 100.0, pressureHpa = SEA_HPA, atMillis = T0)

        val value = WearHikingReadingCalculator.altitude(fix, SEA_HPA, T0 + 4 * HOUR_MS)

        assertEquals(true, (value as WearHikingReadingValue.Altitude).approximate)
    }

    @Test
    fun `a pressure without a fix gives the approximate standard altitude`() {
        val value = WearHikingReadingCalculator.altitude(null, SEA_HPA, T0)

        val altitude = value as WearHikingReadingValue.Altitude
        assertEquals(0.0, altitude.metres, DELTA_M)
        assertEquals(true, altitude.approximate)
    }

    @Test
    fun `neither a pressure nor a fix elevation has no altitude`() {
        val fix = WearHikingFix(ODESA_LAT, ODESA_LON, elevationMeters = null, pressureHpa = null, atMillis = T0)

        assertEquals(WearHikingReadingValue.NoFix, WearHikingReadingCalculator.altitude(fix, null, T0))
    }

    @Test
    fun `no trip reads zero distance`() {
        assertEquals(WearHikingReadingValue.TripDistance(0.0), WearHikingReadingCalculator.tripDistance(0.0))
        assertEquals(WearHikingReadingValue.TripDistance(0.0), WearHikingReadingCalculator.tripDistance(-5.0))
    }

    private fun at(hour: Int): Long = ZonedDateTime.of(2026, 6, 21, hour, 0, 0, 0, KYIV).toInstant().toEpochMilli()

    private fun fixAt(latitude: Double, longitude: Double) =
        WearHikingFix(latitude, longitude, elevationMeters = null, pressureHpa = null, atMillis = T0)

    private companion object {
        val KYIV: ZoneId = ZoneId.of("Europe/Kyiv")
        const val ODESA_LAT = 46.48
        const val ODESA_LON = 30.72
        const val SVALBARD_LAT = 78.22
        const val SVALBARD_LON = 15.65
        const val SEA_HPA = 1013.25f
        const val T0 = 1_000_000L
        const val HOUR_MS = 3_600_000L
        const val DELTA_M = 0.5
    }
}
