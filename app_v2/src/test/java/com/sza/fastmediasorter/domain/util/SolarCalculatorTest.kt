package com.sza.fastmediasorter.domain.util

import com.sza.fastmediasorter.domain.model.tourist.DaylightPhase
import com.sza.fastmediasorter.domain.model.tourist.PolarSolarState
import com.sza.fastmediasorter.domain.model.tourist.TurnBackHint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

class SolarCalculatorTest {

    @Test
    fun calculateSunriseSunset_equator_approx12HourDay() {
        // Quito, Ecuador (near equator)
        val lat = -0.1807
        val lon = -78.4678
        val zone = ZoneId.of("America/Guayaquil")
        val date = LocalDate.of(2026, 3, 20) // Equinox
        val testTime = date.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()

        val result = SolarCalculator.calculateSunriseSunset(lat, lon, testTime, zone)

        assertNotNull(result.sunriseMillis)
        assertNotNull(result.sunsetMillis)
        assertTrue(result.isDaylight)

        val sunriseZoned = ZonedDateTime.ofInstant(Instant.ofEpochMilli(result.sunriseMillis!!), zone)
        val sunsetZoned = ZonedDateTime.ofInstant(Instant.ofEpochMilli(result.sunsetMillis!!), zone)

        // Sunrise should be around 06:00 - 06:30 local time
        assertEquals(6, sunriseZoned.hour)
        // Sunset should be around 18:00 - 18:30 local time
        assertEquals(18, sunsetZoned.hour)
    }

    @Test
    fun calculateSunriseSunset_londonSummer() {
        // London, UK on Summer Solstice
        val lat = 51.5074
        val lon = -0.1278
        val zone = ZoneId.of("Europe/London")
        val date = LocalDate.of(2026, 6, 21)
        val noonTime = date.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()

        val result = SolarCalculator.calculateSunriseSunset(lat, lon, noonTime, zone)

        assertNotNull(result.sunriseMillis)
        assertNotNull(result.sunsetMillis)
        assertTrue(result.isDaylight)

        val sunriseZoned = ZonedDateTime.ofInstant(Instant.ofEpochMilli(result.sunriseMillis!!), zone)
        val sunsetZoned = ZonedDateTime.ofInstant(Instant.ofEpochMilli(result.sunsetMillis!!), zone)

        // Sunrise around 04:43 BST
        assertEquals(4, sunriseZoned.hour)
        // Sunset around 21:21 BST
        assertEquals(21, sunsetZoned.hour)
    }

    @Test
    fun calculateDaylight_utcMidnightCrossingCities_ordersEventsOnLocalDate() {
        val date = LocalDate.of(2026, 6, 21)
        val cities = listOf(
            Triple(ZoneId.of("Europe/Kyiv"), 50.45, 30.52),
            Triple(ZoneId.of("Australia/Sydney"), -33.87, 151.21),
            Triple(ZoneId.of("America/Los_Angeles"), 34.05, -118.24),
        )
        cities.forEach { (zone, lat, lon) ->
            val noon = date.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
            val status = SolarCalculator.calculateDaylight(lat, lon, noon, zone)
            assertEquals(PolarSolarState.NORMAL, status.polarState)
            assertEquals(DaylightPhase.DAYLIGHT, status.phase)
            assertNotNull(status.civilDawnMillis)
            assertNotNull(status.sunriseMillis)
            assertNotNull(status.sunsetMillis)
            assertNotNull(status.civilDuskMillis)
            assertTrue(status.civilDawnMillis!! < status.sunriseMillis!!)
            assertTrue(status.sunriseMillis!! < status.sunsetMillis!!)
            assertTrue(status.sunsetMillis!! < status.civilDuskMillis!!)
        }
    }

    @Test
    fun calculateDaylight_thresholdsForLowLightLightsAndPhases() {
        val zone = ZoneId.of("Europe/Kyiv")
        val date = LocalDate.of(2026, 3, 20)
        val noon = date.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        val base = SolarCalculator.calculateDaylight(50.45, 30.52, noon, zone)
        val sunset = base.sunsetMillis!!
        val dusk = base.civilDuskMillis!!

        val earlyDay = SolarCalculator.calculateDaylight(50.45, 30.52, sunset - 90 * 60_000L, zone)
        assertEquals(DaylightPhase.DAYLIGHT, earlyDay.phase)
        assertFalse(earlyDay.isLowLight)
        assertFalse(earlyDay.showLightsShortcut)

        val lowLightDay = SolarCalculator.calculateDaylight(50.45, 30.52, sunset - 45 * 60_000L, zone)
        assertEquals(DaylightPhase.DAYLIGHT, lowLightDay.phase)
        assertTrue(lowLightDay.isLowLight)
        assertFalse(lowLightDay.showLightsShortcut)

        val urgentLightsDay = SolarCalculator.calculateDaylight(50.45, 30.52, sunset - 20 * 60_000L, zone)
        assertEquals(DaylightPhase.DAYLIGHT, urgentLightsDay.phase)
        assertTrue(urgentLightsDay.isLowLight)
        assertTrue(urgentLightsDay.showLightsShortcut)

        val civilDusk = SolarCalculator.calculateDaylight(50.45, 30.52, sunset + 10 * 60_000L, zone)
        assertEquals(DaylightPhase.CIVIL_TWILIGHT_DUSK, civilDusk.phase)
        assertFalse(civilDusk.isDaylight)
        assertTrue(civilDusk.isLowLight)
        assertTrue(civilDusk.showLightsShortcut)
        assertTrue((civilDusk.remainingCivilTwilightMillis ?: 0L) > 0L)
        assertTrue((civilDusk.countdownMillis ?: 0L) > 0L)
        assertNotNull(civilDusk.nextSunriseMillis)

        val night = SolarCalculator.calculateDaylight(50.45, 30.52, dusk + 30 * 60_000L, zone)
        assertEquals(DaylightPhase.NIGHT, night.phase)
        assertFalse(night.isDaylight)
        assertFalse(night.isLowLight)
        assertTrue(night.showLightsShortcut)
        assertTrue((night.countdownMillis ?: 0L) > 0L)
    }

    @Test
    fun calculateDaylight_polarDayPolarNightAndContinuousTwilight() {
        val svalbardZone = ZoneId.of("Arctic/Longyearbyen")
        val summerNoon = LocalDate.of(2026, 6, 21).atTime(12, 0).atZone(svalbardZone).toInstant().toEpochMilli()
        val polarDay = SolarCalculator.calculateDaylight(78.22, 15.65, summerNoon, svalbardZone)
        assertEquals(PolarSolarState.POLAR_DAY, polarDay.polarState)
        assertEquals(DaylightPhase.POLAR_DAY, polarDay.phase)
        assertTrue(polarDay.isDaylight)
        assertNull(polarDay.countdownMillis)
        assertFalse(polarDay.showLightsShortcut)
        assertNull(polarDay.turnBackHint)

        val winterNoon = LocalDate.of(2026, 12, 21).atTime(12, 0).atZone(svalbardZone).toInstant().toEpochMilli()
        val polarNight = SolarCalculator.calculateDaylight(78.22, 15.65, winterNoon, svalbardZone)
        assertEquals(PolarSolarState.POLAR_NIGHT, polarNight.polarState)
        assertEquals(DaylightPhase.POLAR_NIGHT, polarNight.phase)
        assertFalse(polarNight.isDaylight)
        assertNull(polarNight.countdownMillis)
        assertTrue(polarNight.showLightsShortcut)
        assertNull(polarNight.turnBackHint)

        val reykjavikZone = ZoneId.of("Atlantic/Reykjavik")
        val lateNight = LocalDate.of(2026, 6, 21).atTime(23, 59).atZone(reykjavikZone).toInstant().toEpochMilli()
        val continuousTwilight = SolarCalculator.calculateDaylight(64.15, -21.94, lateNight, reykjavikZone)
        assertEquals(PolarSolarState.NORMAL, continuousTwilight.polarState)
        assertEquals(DaylightPhase.CIVIL_TWILIGHT_DUSK, continuousTwilight.phase)
        assertNull(continuousTwilight.civilDuskMillis)
        assertTrue(continuousTwilight.isLowLight)
    }

    @Test
    fun calculateDaylight_turnBackHintCases() {
        val zone = ZoneId.of("Europe/Kyiv")
        val date = LocalDate.of(2026, 3, 20)
        val noon = date.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        val base = SolarCalculator.calculateDaylight(50.45, 30.52, noon, zone)
        val sunset = base.sunsetMillis!!
        val tripStart = sunset - 4 * 60 * 60_000L
        val expectedTurnBack = tripStart + (sunset - tripStart) / 2L

        assertNull(SolarCalculator.calculateDaylight(50.45, 30.52, noon, zone, tripStartedAtMillis = null).turnBackHint)

        val beforeTurnBack = SolarCalculator.calculateDaylight(
            50.45,
            30.52,
            expectedTurnBack - 30 * 60_000L,
            zone,
            tripStartedAtMillis = tripStart,
        )
        assertEquals(TurnBackHint.TurnBackBy(expectedTurnBack), beforeTurnBack.turnBackHint)

        val pastTurnBack = SolarCalculator.calculateDaylight(
            50.45,
            30.52,
            expectedTurnBack + 10 * 60_000L,
            zone,
            tripStartedAtMillis = tripStart,
        )
        assertEquals(TurnBackHint.PastTurnBack(expectedTurnBack), pastTurnBack.turnBackHint)

        val startedAfterSunset = SolarCalculator.calculateDaylight(
            50.45,
            30.52,
            sunset + 20 * 60_000L,
            zone,
            tripStartedAtMillis = sunset + 5 * 60_000L,
        )
        assertNull(startedAfterSunset.turnBackHint)

        val previousDayTrip = SolarCalculator.calculateDaylight(
            50.45,
            30.52,
            noon,
            zone,
            tripStartedAtMillis = date.minusDays(1).atTime(14, 0).atZone(zone).toInstant().toEpochMilli(),
        )
        assertNull(previousDayTrip.turnBackHint)
    }
}
