package com.sza.fastmediasorter.wear.complication

import android.content.res.Resources
import com.sza.fastmediasorter.wear.R
import com.sza.fastmediasorter.wear.domain.model.UnitSystem
import com.sza.fastmediasorter.wear.domain.model.WearHikingReading
import com.sza.fastmediasorter.wear.domain.tourist.TouristMetricType
import com.sza.fastmediasorter.wear.domain.tourist.WearHikingReadingValue
import com.sza.fastmediasorter.wear.domain.tourist.WearPressureTrend
import io.mockk.every
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.util.Locale
import java.util.TimeZone

class WearHikingReadingFormatterTest {

    private val resources: Resources = mockk()
    private lateinit var savedLocale: Locale
    private lateinit var savedZone: TimeZone

    @Before
    fun setUp() {
        savedLocale = Locale.getDefault()
        savedZone = TimeZone.getDefault()
        Locale.setDefault(Locale.US)
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        every { resources.getString(R.string.wear_tourist_unit_hpa) } returns "hPa"
        every { resources.getString(R.string.wear_tourist_unit_inhg) } returns "inHg"
        every { resources.getString(R.string.wear_tourist_unit_meters) } returns "m"
        every { resources.getString(R.string.wear_tourist_unit_feet) } returns "ft"
        every { resources.getString(R.string.wear_tourist_unit_km) } returns "km"
        every { resources.getString(R.string.wear_tourist_unit_miles) } returns "mi"
    }

    @After
    fun tearDown() {
        Locale.setDefault(savedLocale)
        TimeZone.setDefault(savedZone)
    }

    @Test
    fun `a falling pressure keeps the number and the arrow in the slot`() {
        every {
            resources.getString(R.string.wear_hiking_pressure_falling_a11y, "1013 hPa")
        } returns "Air pressure 1013 hPa, falling"

        val text = metric().format(
            WearHikingReading.PRESSURE,
            WearHikingReadingValue.Pressure(1013.25f, WearPressureTrend.FALLING),
        )

        assertEquals("1013↓", text.shortText)
        assertEquals("Air pressure 1013 hPa, falling", text.contentDescription)
        assertEquals(R.drawable.ic_complication_pressure, text.icon)
        assertEquals(TouristMetricType.PRESSURE, text.focus)
    }

    @Test
    fun `an imperial pressure without a trend reads inches of mercury`() {
        every {
            resources.getString(R.string.wear_hiking_pressure_a11y, "29.92 inHg")
        } returns "Air pressure 29.92 inHg"

        val text = imperial().format(WearHikingReading.PRESSURE, WearHikingReadingValue.Pressure(1013.25f, null))

        assertEquals("29.92", text.shortText)
        assertEquals("Air pressure 29.92 inHg", text.contentDescription)
    }

    @Test
    fun `an approximate altitude carries the tilde`() {
        every {
            resources.getString(R.string.wear_hiking_altitude_approx_a11y, "1234 m")
        } returns "Approximate altitude 1234 m"

        val text = metric().format(WearHikingReading.ALTITUDE, WearHikingReadingValue.Altitude(1234.4, true))

        assertEquals("~1234m", text.shortText)
        assertEquals("Approximate altitude 1234 m", text.contentDescription)
        assertEquals(TouristMetricType.ALTITUDE, text.focus)
    }

    @Test
    fun `an imperial altitude reads feet`() {
        every { resources.getString(R.string.wear_hiking_altitude_a11y, "328 ft") } returns "Altitude 328 ft"

        val text = imperial().format(WearHikingReading.ALTITUDE, WearHikingReadingValue.Altitude(100.0, false))

        assertEquals("328ft", text.shortText)
    }

    @Test
    fun `trip distance has one decimal below a hundred and none above`() {
        every { resources.getString(R.string.wear_hiking_trip_distance_a11y, any<String>()) } returns "Trip"

        val short = metric().format(WearHikingReading.TRIP_DISTANCE, WearHikingReadingValue.TripDistance(12_340.0))
        val long = metric().format(WearHikingReading.TRIP_DISTANCE, WearHikingReadingValue.TripDistance(123_400.0))
        val none = metric().format(WearHikingReading.TRIP_DISTANCE, WearHikingReadingValue.TripDistance(0.0))

        assertEquals("12.3km", short.shortText)
        assertEquals("123km", long.shortText)
        assertEquals("0km", none.shortText)
        assertEquals(TouristMetricType.TRIP_DISTANCE, none.focus)
    }

    @Test
    fun `an imperial trip reads miles`() {
        every { resources.getString(R.string.wear_hiking_trip_distance_a11y, "7.6 mi") } returns "Trip distance 7.6 mi"

        val text = imperial().format(WearHikingReading.TRIP_DISTANCE, WearHikingReadingValue.TripDistance(12_230.0))

        assertEquals("7.6mi", text.shortText)
    }

    @Test
    fun `the sun before a position shows the dashes and invites to open Tourist`() {
        every { resources.getString(R.string.wear_hiking_label_sun) } returns "Sunset and sunrise"
        every {
            resources.getString(R.string.wear_hiking_no_fix_a11y, "Sunset and sunrise")
        } returns "Sunset and sunrise: no position yet. Tap to open Tourist."

        val text = metric().format(WearHikingReading.SUN, WearHikingReadingValue.NoFix)

        assertEquals("--", text.shortText)
        assertEquals("Sunset and sunrise: no position yet. Tap to open Tourist.", text.contentDescription)
        assertEquals(TouristMetricType.SUN_TIME, text.focus)
    }

    @Test
    fun `a sunset follows the unit system clock`() {
        every { resources.getString(R.string.wear_hiking_sunset_a11y, "19:30") } returns "Sunset at 19:30"
        every { resources.getString(R.string.wear_hiking_sunset_a11y, "7:30 PM") } returns "Sunset at 7:30 PM"
        val value = WearHikingReadingValue.SunEvent(atMillis = SUNSET_UTC_MILLIS, isSunset = true)

        val metricText = metric().format(WearHikingReading.SUN, value)
        val imperialText = imperial().format(WearHikingReading.SUN, value)

        assertEquals("19:30", metricText.shortText)
        assertEquals("7:30 PM", imperialText.shortText)
        assertEquals(R.drawable.ic_complication_sunset, metricText.icon)
    }

    @Test
    fun `a watch without a barometer shows the short unavailable mark`() {
        every { resources.getString(R.string.wear_hiking_unavailable_short) } returns "N/A"
        every {
            resources.getString(R.string.wear_hiking_pressure_unavailable_a11y)
        } returns "No barometer on this watch"

        val text = metric().format(WearHikingReading.PRESSURE, WearHikingReadingValue.Unavailable)

        assertEquals("N/A", text.shortText)
        assertEquals("No barometer on this watch", text.contentDescription)
    }

    private fun metric() = WearHikingReadingFormatter(resources, UnitSystem.METRIC)

    private fun imperial() = WearHikingReadingFormatter(resources, UnitSystem.IMPERIAL)

    private companion object {
        // 2026-06-21T19:30:00Z
        const val SUNSET_UTC_MILLIS = 1_782_070_200_000L
    }
}
