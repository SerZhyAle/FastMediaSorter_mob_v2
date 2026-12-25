package com.sza.fastmediasorter.ui.tourist.helpers

import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.format.QuantityFormatter
import com.sza.fastmediasorter.domain.model.UnitSystem
import com.sza.fastmediasorter.domain.model.tourist.ElevationSource
import com.sza.fastmediasorter.domain.model.tourist.SavedSpot
import com.sza.fastmediasorter.domain.model.tourist.SpotOrigin
import com.sza.fastmediasorter.domain.model.tourist.TouristDashboardState
import com.sza.fastmediasorter.domain.model.tourist.TripStats
import com.sza.fastmediasorter.domain.model.tourist.WaypointStats
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * FMSAND-5771: verifies Tourist tile status labels do not claim satellite search before permission
 * or while Location is off, and web-backed weather tiles never announce "Sensor unavailable".
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TouristTileStatusBuildersTest {

    private val context = RuntimeEnvironment.getApplication()
    private val formatter = TouristTileValueFormatter(context, QuantityFormatter(context)) { UnitSystem.METRIC }
    private val sunBuilder = TouristSunTileContentBuilder(context, formatter)
    private val weatherBuilder = TouristWeatherTileContentBuilder(context, formatter)
    private val navigationBuilder = TouristNavigationTileContentBuilder(context, formatter)
    private val motionBuilder = TouristMotionTileContentBuilder(context, formatter)
    private val waypointBuilder = TouristWaypointTileContentBuilder(context, formatter)

    @Test
    fun `sun tile shows permission required before location grant instead of searching for satellites`() {
        val state = TouristDashboardState(hasLocationPermission = false, isLocationEnabled = false)

        val content = sunBuilder.sunTime(state)

        val expected = context.getString(R.string.tourist_status_permission_required)
        assertEquals(expected, content.detail)
        assertEquals(expected, content.tileSubtitle)
    }

    @Test
    fun `sun tile shows location off when permission granted but device location is disabled`() {
        val state = TouristDashboardState(hasLocationPermission = true, isLocationEnabled = false)

        val content = sunBuilder.sunTime(state)

        val expected = context.getString(R.string.tourist_status_location_off)
        assertEquals(expected, content.detail)
        assertEquals(expected, content.tileSubtitle)
    }

    @Test
    fun `sun tile shows acquiring fix only when permission is granted and location is enabled`() {
        val state = TouristDashboardState(hasLocationPermission = true, isLocationEnabled = true)

        val content = sunBuilder.sunTime(state)

        val expected = context.getString(R.string.tourist_status_no_fix)
        assertEquals(expected, content.detail)
        assertEquals(expected, content.tileSubtitle)
    }

    @Test
    fun `weather tile never announces sensor unavailable and reports location or network status`() {
        val sensorUnavailable = context.getString(R.string.tourist_status_sensor_unavailable)

        val noPerm = weatherBuilder.weather(
            TouristDashboardState(hasLocationPermission = false, isLocationEnabled = false),
        )
        assertEquals(context.getString(R.string.tourist_status_permission_required), noPerm.detail)
        assertFalse(noPerm.spokenDescription.contains(sensorUnavailable))

        val locOff = weatherBuilder.weather(
            TouristDashboardState(hasLocationPermission = true, isLocationEnabled = false),
        )
        assertEquals(context.getString(R.string.tourist_status_location_off), locOff.detail)
        assertFalse(locOff.spokenDescription.contains(sensorUnavailable))

        val waiting = weatherBuilder.weather(
            TouristDashboardState(hasLocationPermission = true, isLocationEnabled = true),
        )
        assertEquals(context.getString(R.string.tourist_status_no_data), waiting.detail)
        assertTrue(waiting.spokenDescription.contains(context.getString(R.string.tourist_status_no_data)))
        assertFalse(waiting.spokenDescription.contains(sensorUnavailable))
    }

    @Test
    fun `dew point shows location status when empty and attribution when populated`() {
        val emptyOff = weatherBuilder.dewPoint(
            TouristDashboardState(hasLocationPermission = true, isLocationEnabled = false),
        )
        assertEquals(context.getString(R.string.tourist_status_location_off), emptyOff.detail)

        val populated = weatherBuilder.dewPoint(
            TouristDashboardState(hasLocationPermission = true, isLocationEnabled = true, dewPointCelsius = 11.5f),
        )
        assertEquals(context.getString(R.string.launcher_gadget_weather_attribution), populated.detail)
    }

    @Test
    fun `coordinates, gps accuracy, altitude and waypoint reflect location-off state`() {
        val spot = SavedSpot(
            id = "spot-1",
            label = "Camp",
            latitude = 49.8397,
            longitude = 24.0297,
            accuracyMeters = 5f,
            altitudeMeters = null,
            altitudeSource = null,
            altitudeReference = null,
            origin = SpotOrigin.PHONE,
            savedAtMillis = 1L,
            modifiedAtMillis = 1L,
        )
        val state = TouristDashboardState(
            hasLocationPermission = true,
            isLocationEnabled = false,
            waypoint = WaypointStats(active = spot, reading = null),
        )
        val expected = context.getString(R.string.tourist_status_location_off)

        assertEquals(expected, navigationBuilder.coordinates(state).detail)
        assertEquals(expected, navigationBuilder.gpsAccuracy(state).detail)
        assertEquals(expected, motionBuilder.altitude(state).detail)
        assertEquals(expected, waypointBuilder.waypoint(state).detail)
        assertEquals(R.string.tourist_status_location_off, locationStatusRes(state))
    }

    @Test
    fun `coordinates tile marks a position without a trusted accuracy as approximate`() {
        val state = TouristDashboardState(latitude = 35.951234, longitude = 14.394567)

        val content = navigationBuilder.coordinates(state)

        assertEquals("35.95123,\n14.39457", content.value)
        assertEquals(context.getString(R.string.tourist_detail_coordinates_approximate), content.detail)
    }

    @Test
    fun `weather, pressure and level tiles use distinct icons`() {
        val state = TouristDashboardState()
        val icons = listOf(
            weatherBuilder.wind(state).iconRes,
            weatherBuilder.cloudCover(state).iconRes,
            weatherBuilder.humidity(state).iconRes,
            weatherBuilder.precipitation(state).iconRes,
            weatherBuilder.feelsLike(state).iconRes,
            weatherBuilder.dewPoint(state).iconRes,
            motionBuilder.pressure(state).iconRes,
            navigationBuilder.level(state).iconRes,
        )
        assertEquals(icons.size, icons.toSet().size)
    }

    @Test
    fun `elevation gain shows placeholder until sensor baseline exists`() {
        val noBaseline = motionBuilder.elevationGainLoss(
            TouristDashboardState(trip = TripStats(gainMeters = 0.0, elevationSource = null)),
        )
        assertEquals(TouristTileValueFormatter.NO_VALUE, noBaseline.value)
        assertEquals(context.getString(R.string.tourist_status_accumulating), noBaseline.detail)

        val withBaseline = motionBuilder.elevationGainLoss(
            TouristDashboardState(
                trip = TripStats(gainMeters = 12.0, lossMeters = 4.0, elevationSource = ElevationSource.GPS),
            ),
        )
        assertEquals("12", withBaseline.value)
    }
}
