package com.sza.fastmediasorter.wear.domain.tourist

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WearHikingSnapshotCodecTest {

    @Test
    fun `a snapshot with a fix and two samples survives a round trip`() {
        val snapshot = WearHikingSnapshot(
            fix = WearHikingFix(
                latitude = 46.48,
                longitude = 30.72,
                elevationMeters = 41.5,
                pressureHpa = 1012.25f,
                atMillis = T0,
            ),
            pressureSamples = listOf(
                WearPressureSample(T0, 1012.25f),
                WearPressureSample(T0 + MINUTE_MS, 1012.0f),
            ),
        )

        assertEquals(snapshot, WearHikingSnapshotCodec.decode(WearHikingSnapshotCodec.encode(snapshot)))
    }

    @Test
    fun `a snapshot without a fix survives a round trip`() {
        val snapshot = WearHikingSnapshot(fix = null, pressureSamples = listOf(WearPressureSample(T0, 990f)))

        assertEquals(snapshot, WearHikingSnapshotCodec.decode(WearHikingSnapshotCodec.encode(snapshot)))
    }

    @Test
    fun `a fix without elevation or pressure survives a round trip`() {
        val snapshot = WearHikingSnapshot(
            fix = WearHikingFix(46.48, 30.72, elevationMeters = null, pressureHpa = null, atMillis = T0),
            pressureSamples = emptyList(),
        )

        assertEquals(snapshot, WearHikingSnapshotCodec.decode(WearHikingSnapshotCodec.encode(snapshot)))
    }

    @Test
    fun `another version decodes to null`() {
        val raw = listOf("2", "46.48", "30.72", "", "", T0.toString(), "").joinToString(FIELD_SEPARATOR)

        assertNull(WearHikingSnapshotCodec.decode(raw))
    }

    @Test
    fun `a malformed number decodes to null`() {
        val raw = listOf("1", "north", "30.72", "", "", T0.toString(), "").joinToString(FIELD_SEPARATOR)

        assertNull(WearHikingSnapshotCodec.decode(raw))
    }

    @Test
    fun `a malformed sample decodes to null`() {
        val raw = listOf("1", "", "", "", "", "", "${T0}x").joinToString(FIELD_SEPARATOR)

        assertNull(WearHikingSnapshotCodec.decode(raw))
    }

    @Test
    fun `null decodes to null`() {
        assertNull(WearHikingSnapshotCodec.decode(null))
    }

    @Test
    fun `a state without coordinates gives no fix`() {
        assertNull(WearHikingFix.from(WearTouristState(latitude = 46.48), T0))
    }

    @Test
    fun `an ellipsoid GPS height yields to a calibrated barometric altitude`() {
        val state = WearTouristState(
            latitude = 46.48,
            longitude = 30.72,
            altitudeMeters = ELLIPSOID_HEIGHT,
            gpsAltitudeIsEllipsoid = true,
            baroAltitudeMeters = BARO_HEIGHT,
            baroAltitudeApproximate = false,
            pressureHpa = 1012.25f,
        )

        val fix = WearHikingFix.from(state, T0)

        assertEquals(WearHikingFix(46.48, 30.72, BARO_HEIGHT, 1012.25f, T0), fix)
    }

    @Test
    fun `an ellipsoid GPS height with an approximate barometric altitude leaves the elevation unknown`() {
        val state = WearTouristState(
            latitude = 46.48,
            longitude = 30.72,
            altitudeMeters = ELLIPSOID_HEIGHT,
            gpsAltitudeIsEllipsoid = true,
            baroAltitudeMeters = BARO_HEIGHT,
            baroAltitudeApproximate = true,
        )

        assertNull(WearHikingFix.from(state, T0)?.elevationMeters)
    }

    @Test
    fun `a sea-level GPS height is taken as it is`() {
        val state = WearTouristState(latitude = 46.48, longitude = 30.72, altitudeMeters = BARO_HEIGHT)

        assertEquals(BARO_HEIGHT, WearHikingFix.from(state, T0)?.elevationMeters)
    }

    private companion object {
        const val T0 = 1_000_000L
        const val MINUTE_MS = 60_000L
        const val FIELD_SEPARATOR = "\u001F"
        const val ELLIPSOID_HEIGHT = 72.0
        const val BARO_HEIGHT = 41.5
    }
}
