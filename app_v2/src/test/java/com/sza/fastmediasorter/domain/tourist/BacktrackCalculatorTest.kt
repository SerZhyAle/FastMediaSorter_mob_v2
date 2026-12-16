package com.sza.fastmediasorter.domain.tourist

import com.sza.fastmediasorter.domain.model.tourist.HeadingSource
import com.sza.fastmediasorter.domain.model.tourist.SavedSpot
import com.sza.fastmediasorter.domain.model.tourist.SpotAltitudeReference
import com.sza.fastmediasorter.domain.model.tourist.SpotAltitudeSource
import com.sza.fastmediasorter.domain.model.tourist.SpotOrigin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BacktrackCalculatorTest {

    private val metresPerDegree = 6_371_008.8 * Math.PI / 180.0

    private fun spot(
        lat: Double = 46.0 + 100.0 / metresPerDegree,
        lon: Double = 30.0,
        altitude: Double? = 120.0,
        source: SpotAltitudeSource? = SpotAltitudeSource.GPS,
        reference: SpotAltitudeReference? = SpotAltitudeReference.MSL,
        origin: SpotOrigin = SpotOrigin.PHONE,
    ) = SavedSpot(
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
        source: SpotAltitudeSource? = SpotAltitudeSource.GPS,
        reference: SpotAltitudeReference? = SpotAltitudeReference.MSL,
        origin: SpotOrigin = SpotOrigin.PHONE,
    ) = BacktrackPosition(46.0, 30.0, altitude, source, reference, origin)

    private val compass = HeadingInput(
        compassTrueDegrees = 30f,
        compassReliable = true,
        magneticInterference = false,
        courseDegrees = 90f,
    )

    @Test
    fun `hundred metres north measures within half a metre`() {
        val reading = BacktrackCalculator.compute(here(), spot(), compass)

        assertEquals(100.0, reading.distanceMeters, 0.5)
    }

    @Test
    fun `bearing due north and due east`() {
        val north = BacktrackCalculator.compute(here(), spot(), compass)
        val east = BacktrackCalculator.compute(here(), spot(lat = 46.0, lon = 30.001), compass)

        assertEquals(0f, north.bearingTrueDegrees, 0.01f)
        assertEquals(90f, east.bearingTrueDegrees, 0.01f)
    }

    @Test
    fun `arrow is bearing minus heading wrapped`() {
        val reading = BacktrackCalculator.compute(here(), spot(), compass)

        assertEquals(HeadingSource.COMPASS, reading.headingSource)
        assertEquals(330f, reading.arrowDegrees!!, 0.01f)
        assertFalse(reading.calibrationAdvised)
    }

    @Test
    fun `disturbed compass falls back to course and advises calibration`() {
        val reading = BacktrackCalculator.compute(here(), spot(), compass.copy(magneticInterference = true))

        assertEquals(HeadingSource.COURSE, reading.headingSource)
        assertEquals(270f, reading.arrowDegrees!!, 0.01f)
        assertTrue(reading.calibrationAdvised)
    }

    @Test
    fun `no heading leaves the arrow empty`() {
        val reading = BacktrackCalculator.compute(
            here(),
            spot(),
            HeadingInput(null, compassReliable = false, magneticInterference = false, courseDegrees = null),
        )

        assertEquals(HeadingSource.NONE, reading.headingSource)
        assertNull(reading.arrowDegrees)
        assertFalse(reading.calibrationAdvised)
    }

    @Test
    fun `gps msl pair gives an elevation difference`() {
        val reading = BacktrackCalculator.compute(here(), spot(), compass)

        assertEquals(20.0, reading.elevationDeltaMeters!!, 1e-9)
    }

    @Test
    fun `gps against barometric gives no elevation difference`() {
        val target = spot(source = SpotAltitudeSource.BAROMETRIC, reference = SpotAltitudeReference.PRESSURE)

        assertNull(BacktrackCalculator.compute(here(), target, compass).elevationDeltaMeters)
    }

    @Test
    fun `msl against ellipsoid gives no elevation difference`() {
        val target = spot(reference = SpotAltitudeReference.ELLIPSOID)

        assertNull(BacktrackCalculator.compute(here(), target, compass).elevationDeltaMeters)
    }

    @Test
    fun `barometric from different devices gives no elevation difference`() {
        val baro = SpotAltitudeSource.BAROMETRIC
        val pressure = SpotAltitudeReference.PRESSURE
        val target = spot(source = baro, reference = pressure, origin = SpotOrigin.WATCH)
        val from = here(source = baro, reference = pressure, origin = SpotOrigin.PHONE)

        assertNull(BacktrackCalculator.compute(from, target, compass).elevationDeltaMeters)
    }

    @Test
    fun `barometric from the same device gives an elevation difference`() {
        val baro = SpotAltitudeSource.BAROMETRIC
        val pressure = SpotAltitudeReference.PRESSURE
        val target = spot(source = baro, reference = pressure)
        val from = here(source = baro, reference = pressure)

        assertEquals(20.0, BacktrackCalculator.compute(from, target, compass).elevationDeltaMeters!!, 1e-9)
    }
}
