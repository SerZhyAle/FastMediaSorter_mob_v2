package com.sza.fastmediasorter.wear.domain.tourist

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

/**
 * Sydney's sunrise and Los Angeles' sunset fall on a different UTC date than the local one;
 * Kyiv's do not, so it pins that the fix leaves the ordinary case alone.
 */
class WearSolarCalculatorTest {

    private val date = LocalDate.of(2026, 6, 21)

    private data class City(val zone: String, val latitude: Double, val longitude: Double)

    private val cities = listOf(
        City("Europe/Kyiv", 50.45, 30.52),
        City("Australia/Sydney", -33.87, 151.21),
        City("America/Los_Angeles", 34.05, -118.24),
    )

    private fun at(city: City, hour: Int): WearSolarCalculator.SolarTimes {
        val zoneId = ZoneId.of(city.zone)
        val millis = LocalDateTime.of(date, LocalTime.of(hour, 0))
            .atZone(zoneId).toInstant().toEpochMilli()
        return WearSolarCalculator.calculateSunriseSunset(city.latitude, city.longitude, millis, zoneId)
    }

    private fun localDateOf(millis: Long?, zone: String): LocalDate {
        assertNotNull(millis)
        return Instant.ofEpochMilli(millis!!).atZone(ZoneId.of(zone)).toLocalDate()
    }

    @Test
    fun `sunrise and sunset fall on the local date`() {
        cities.forEach { city ->
            val times = at(city, hour = 12)
            assertEquals(city.zone, date, localDateOf(times.sunriseMillis, city.zone))
            assertEquals(city.zone, date, localDateOf(times.sunsetMillis, city.zone))
            assertTrue(city.zone, times.sunriseMillis!! < times.sunsetMillis!!)
        }
    }

    @Test
    fun `daylight only between sunrise and sunset`() {
        cities.forEach { city ->
            assertFalse(city.zone, at(city, hour = 3).isDaylight)
            assertTrue(city.zone, at(city, hour = 12).isDaylight)
            assertFalse(city.zone, at(city, hour = 23).isDaylight)
        }
    }

    @Test
    fun `civil twilight and countdown across cities`() {
        cities.forEach { city ->
            val zoneId = ZoneId.of(city.zone)
            val noon = LocalDateTime.of(date, LocalTime.of(12, 0)).atZone(zoneId).toInstant().toEpochMilli()
            val status = WearSolarCalculator.calculateDaylight(city.latitude, city.longitude, noon, zoneId)
            assertEquals(WearPolarSolarState.NORMAL, status.polarState)
            assertNotNull(status.civilDawnMillis)
            assertNotNull(status.civilDuskMillis)
            assertTrue(status.civilDawnMillis!! < status.sunriseMillis!!)
            assertTrue(status.sunsetMillis!! < status.civilDuskMillis!!)
        }
    }

    @Test
    fun `polar day night continuous twilight and turn back hint`() {
        val svalbard = ZoneId.of("Arctic/Longyearbyen")
        val summer = LocalDate.of(2026, 6, 21).atTime(12, 0).atZone(svalbard).toInstant().toEpochMilli()
        val polarDay = WearSolarCalculator.calculateDaylight(78.22, 15.65, summer, svalbard)
        assertEquals(WearPolarSolarState.POLAR_DAY, polarDay.polarState)
        assertNull(polarDay.countdownMillis)

        val winter = LocalDate.of(2026, 12, 21).atTime(12, 0).atZone(svalbard).toInstant().toEpochMilli()
        val polarNight = WearSolarCalculator.calculateDaylight(78.22, 15.65, winter, svalbard)
        assertEquals(WearPolarSolarState.POLAR_NIGHT, polarNight.polarState)
        assertNull(polarNight.countdownMillis)

        val kyivZone = ZoneId.of("Europe/Kyiv")
        val springNoon = LocalDate.of(2026, 3, 20).atTime(12, 0).atZone(kyivZone).toInstant().toEpochMilli()
        val base = WearSolarCalculator.calculateDaylight(50.45, 30.52, springNoon, kyivZone)
        val sunset = base.sunsetMillis!!
        val tripStart = sunset - 4 * 60 * 60_000L
        val expectedTurnBack = tripStart + (sunset - tripStart) / 2L

        val beforeMid = WearSolarCalculator.calculateDaylight(
            50.45,
            30.52,
            expectedTurnBack - 15 * 60_000L,
            kyivZone,
            tripStartedAtMillis = tripStart,
        )
        assertEquals(WearTurnBackHint.TurnBackBy(expectedTurnBack), beforeMid.turnBackHint)

        val lowLight = WearSolarCalculator.calculateDaylight(
            50.45,
            30.52,
            sunset - 30 * 60_000L,
            kyivZone,
            tripStartedAtMillis = tripStart,
        )
        assertTrue(lowLight.isLowLight)
        assertEquals(WearTurnBackHint.PastTurnBack(expectedTurnBack), lowLight.turnBackHint)
    }
}
