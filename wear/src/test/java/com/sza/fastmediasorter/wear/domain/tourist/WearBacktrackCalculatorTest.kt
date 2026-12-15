package com.sza.fastmediasorter.wear.domain.tourist

// FMSAND-5665: mirror of app_v2 test domain/tourist/BacktrackCalculatorTest.kt; change both together.

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WearBacktrackCalculatorTest {

    private val metresPerDegree = 6_371_008.8 * Math.PI / 180.0

    private fun spot(
        lat: Double = 46.0 + 100.0 / metresPerDegree,
        lon: Double = 30.0,
        altitude: Double? = 120.0,
        source: WearSpotAltitudeSource? = WearSpotAltitudeSource.GPS,
        reference: WearSpotAltitudeReference? = WearSpotAltitudeReference.MSL,
        origin: WearSpotOrigin = WearSpotOrigin.PHONE,
    ) = WearSavedSpot(
        id = "a",
        label = "Car",
        latitude = lat,
        longitude = lon,
        accuracyMeters = 5f,
        altitudeMeters = altitude,
        altitudeSource = source,
        altitudeReference = reference,
        origin = origin,
        savedAtMillis = 1L,
        modifiedAtMillis = 1L,
    )

    private fun here(
        altitude: Double? = 100.0,
        source: WearSpotAltitudeSource? = WearSpotAltitudeSource.GPS,
        reference: WearSpotAltitudeReference? = WearSpotAltitudeReference.MSL,
        origin: WearSpotOrigin = WearSpotOrigin.PHONE,
    ) = WearBacktrackPosition(46.0, 30.0, altitude, source, reference, origin)

    private val compass = WearHeadingInput(
        compassTrueDegrees = 30f,
        compassReliable = true,
        magneticInterference = false,
        courseDegrees = 90f,
    )

    @Test
    fun `hundred metres north measures within half a metre`() {
        val reading = WearBacktrackCalculator.compute(here(), spot(), compass)

        assertEquals(100.0, reading.distanceMeters, 0.5)
    }

    @Test
    fun `bearing due north and due east`() {
        val north = WearBacktrackCalculator.compute(here(), spot(), compass)
        val east = WearBacktrackCalculator.compute(here(), spot(lat = 46.0, lon = 30.001), compass)

        assertEquals(0f, north.bearingTrueDegrees, 0.01f)
        assertEquals(90f, east.bearingTrueDegrees, 0.01f)
    }

    @Test
    fun `arrow is bearing minus heading wrapped`() {
        val reading = WearBacktrackCalculator.compute(here(), spot(), compass)

        assertEquals(WearHeadingSource.COMPASS, reading.headingSource)
        assertEquals(330f, reading.arrowDegrees!!, 0.01f)
        assertFalse(reading.calibrationAdvised)
    }

    @Test
    fun `disturbed compass falls back to course and advises calibration`() {
        val reading = WearBacktrackCalculator.compute(here(), spot(), compass.copy(magneticInterference = true))

        assertEquals(WearHeadingSource.COURSE, reading.headingSource)
        assertEquals(270f, reading.arrowDegrees!!, 0.01f)
        assertTrue(reading.calibrationAdvised)
    }

    @Test
    fun `no heading leaves the arrow empty`() {
        val reading = WearBacktrackCalculator.compute(
            here(),
            spot(),
            WearHeadingInput(null, compassReliable = false, magneticInterference = false, courseDegrees = null),
        )

        assertEquals(WearHeadingSource.NONE, reading.headingSource)
        assertNull(reading.arrowDegrees)
        assertFalse(reading.calibrationAdvised)
    }

    @Test
    fun `gps msl pair gives an elevation difference`() {
        val reading = WearBacktrackCalculator.compute(here(), spot(), compass)

        assertEquals(20.0, reading.elevationDeltaMeters!!, 1e-9)
    }

    @Test
    fun `gps against barometric gives no elevation difference`() {
        val target = spot(source = WearSpotAltitudeSource.BAROMETRIC, reference = WearSpotAltitudeReference.PRESSURE)

        assertNull(WearBacktrackCalculator.compute(here(), target, compass).elevationDeltaMeters)
    }

    @Test
    fun `msl against ellipsoid gives no elevation difference`() {
        val target = spot(reference = WearSpotAltitudeReference.ELLIPSOID)

        assertNull(WearBacktrackCalculator.compute(here(), target, compass).elevationDeltaMeters)
    }

    @Test
    fun `barometric from different devices gives no elevation difference`() {
        val baro = WearSpotAltitudeSource.BAROMETRIC
        val pressure = WearSpotAltitudeReference.PRESSURE
        val target = spot(source = baro, reference = pressure, origin = WearSpotOrigin.WATCH)
        val from = here(source = baro, reference = pressure, origin = WearSpotOrigin.PHONE)

        assertNull(WearBacktrackCalculator.compute(from, target, compass).elevationDeltaMeters)
    }

    @Test
    fun `barometric from the same device gives an elevation difference`() {
        val baro = WearSpotAltitudeSource.BAROMETRIC
        val pressure = WearSpotAltitudeReference.PRESSURE
        val target = spot(source = baro, reference = pressure)
        val from = here(source = baro, reference = pressure)

        assertEquals(20.0, WearBacktrackCalculator.compute(from, target, compass).elevationDeltaMeters!!, 1e-9)
    }
}
