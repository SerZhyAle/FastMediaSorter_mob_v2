package com.sza.fastmediasorter.data.location

import android.Manifest
import android.content.Context
import android.location.Location
import android.location.LocationManager
import com.sza.fastmediasorter.domain.model.map.MapPoint
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * FMSAND-5771: verifies indoor platform FUSED_PROVIDER and PASSIVE_PROVIDER fallbacks and the
 * Location-OFF guard in [PlatformDeviceLocationSource].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PlatformDeviceLocationSourceTest {

    private val app = RuntimeEnvironment.getApplication()
    private lateinit var locationManager: LocationManager
    private lateinit var source: PlatformDeviceLocationSource

    @Before
    fun setUp() {
        locationManager = app.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        source = PlatformDeviceLocationSource(app)
    }

    @Test
    fun `returns null when no location permission is granted`() = runTest {
        shadowOf(locationManager).setLocationEnabled(true)
        shadowOf(locationManager).setProviderEnabled(LocationManager.FUSED_PROVIDER, true)
        shadowOf(locationManager).setLastKnownLocation(
            LocationManager.FUSED_PROVIDER,
            location(LocationManager.FUSED_PROVIDER, FUSED_LAT, FUSED_LON, FUSED_TIME_MS),
        )

        assertNull(source.lastKnownPoint())
    }

    @Test
    fun `returns null when system location is turned off even if providers hold cached fixes`() = runTest {
        shadowOf(app).grantPermissions(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        )
        shadowOf(locationManager).setLocationEnabled(false)
        shadowOf(locationManager).setLastKnownLocation(
            LocationManager.FUSED_PROVIDER,
            location(LocationManager.FUSED_PROVIDER, FUSED_LAT, FUSED_LON, FUSED_TIME_MS),
        )
        shadowOf(locationManager).setLastKnownLocation(
            LocationManager.PASSIVE_PROVIDER,
            location(LocationManager.PASSIVE_PROVIDER, PASSIVE_LAT, PASSIVE_LON, PASSIVE_TIME_MS),
        )

        assertNull(source.lastKnownPoint())
    }

    @Test
    fun `falls back to FUSED_PROVIDER when GPS and network providers have no indoor fix`() = runTest {
        shadowOf(app).grantPermissions(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        )
        shadowOf(locationManager).setLocationEnabled(true)
        shadowOf(locationManager).setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        shadowOf(locationManager).setProviderEnabled(LocationManager.NETWORK_PROVIDER, true)
        shadowOf(locationManager).setProviderEnabled(LocationManager.FUSED_PROVIDER, true)
        shadowOf(locationManager).setLastKnownLocation(
            LocationManager.FUSED_PROVIDER,
            location(LocationManager.FUSED_PROVIDER, FUSED_LAT, FUSED_LON, FUSED_TIME_MS),
        )

        assertEquals(MapPoint(FUSED_LAT, FUSED_LON), source.lastKnownPoint())
    }

    @Test
    fun `prefers fresher FUSED_PROVIDER fix over older GPS fix`() = runTest {
        shadowOf(app).grantPermissions(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        )
        shadowOf(locationManager).setLocationEnabled(true)
        shadowOf(locationManager).setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        shadowOf(locationManager).setProviderEnabled(LocationManager.FUSED_PROVIDER, true)
        shadowOf(locationManager).setLastKnownLocation(
            LocationManager.GPS_PROVIDER,
            location(LocationManager.GPS_PROVIDER, OLD_GPS_LAT, OLD_GPS_LON, OLD_GPS_TIME_MS),
        )
        shadowOf(locationManager).setLastKnownLocation(
            LocationManager.FUSED_PROVIDER,
            location(LocationManager.FUSED_PROVIDER, FUSED_LAT, FUSED_LON, FUSED_TIME_MS),
        )

        assertEquals(MapPoint(FUSED_LAT, FUSED_LON), source.lastKnownPoint())
    }

    @Test
    fun `falls back to PASSIVE_PROVIDER when GPS, network and fused providers return null`() = runTest {
        shadowOf(app).grantPermissions(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        )
        shadowOf(locationManager).setLocationEnabled(true)
        shadowOf(locationManager).setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        shadowOf(locationManager).setProviderEnabled(LocationManager.NETWORK_PROVIDER, true)
        shadowOf(locationManager).setProviderEnabled(LocationManager.FUSED_PROVIDER, false)
        shadowOf(locationManager).setLastKnownLocation(
            LocationManager.PASSIVE_PROVIDER,
            location(LocationManager.PASSIVE_PROVIDER, PASSIVE_LAT, PASSIVE_LON, PASSIVE_TIME_MS),
        )

        assertEquals(MapPoint(PASSIVE_LAT, PASSIVE_LON), source.lastKnownPoint())
    }

    private fun location(provider: String, lat: Double, lon: Double, timeMs: Long): Location =
        Location(provider).apply {
            latitude = lat
            longitude = lon
            time = timeMs
        }

    private companion object {
        const val FUSED_LAT = 35.947229
        const val FUSED_LON = 14.394311
        const val FUSED_TIME_MS = 200_000L
        const val OLD_GPS_LAT = 50.4501
        const val OLD_GPS_LON = 30.5234
        const val OLD_GPS_TIME_MS = 100_000L
        const val PASSIVE_LAT = 49.8397
        const val PASSIVE_LON = 24.0297
        const val PASSIVE_TIME_MS = 150_000L
    }
}
