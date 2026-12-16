package com.sza.fastmediasorter.wear.complication

import android.content.res.Resources
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import com.sza.fastmediasorter.wear.R
import com.sza.fastmediasorter.wear.core.util.WearUnitDateTimeFormatter
import com.sza.fastmediasorter.wear.core.util.WearUnitScale
import com.sza.fastmediasorter.wear.domain.model.UnitSystem
import com.sza.fastmediasorter.wear.domain.model.WearHikingReading
import com.sza.fastmediasorter.wear.domain.tourist.TouristMetricType
import com.sza.fastmediasorter.wear.domain.tourist.WearHikingReadingValue
import com.sza.fastmediasorter.wear.domain.tourist.WearPressureTrend
import java.util.Locale
import kotlin.math.roundToInt

/** One hiking reading as a face slot renders it, already in the watch's language. */
data class WearHikingReadingText(
    val shortText: String,
    val contentDescription: String,
    @DrawableRes val icon: Int,
    val focus: TouristMetricType,
)

/**
 * FMSAND-5669: puts a hiking reading into words. The short text keeps only the number, the unit and the
 * trend arrow so it fits an 87 px dial slot in every language; the words go to the content description.
 *
 * The clock length follows [unitSystem] through [timeFormatter], as every watch surface does (S2795).
 */
class WearHikingReadingFormatter(
    private val resources: Resources,
    private val unitSystem: UnitSystem,
    private val timeFormatter: WearUnitDateTimeFormatter = WearUnitDateTimeFormatter(),
) {

    private val isMetric = unitSystem == UnitSystem.METRIC

    fun format(reading: WearHikingReading, value: WearHikingReadingValue): WearHikingReadingText {
        val focus = focusOf(reading)
        return when (value) {
            is WearHikingReadingValue.SunEvent -> formatSunEvent(value, focus)
            is WearHikingReadingValue.SunPolar -> formatSunPolar(value, focus)
            is WearHikingReadingValue.Pressure -> formatPressure(value, focus)
            is WearHikingReadingValue.Altitude -> formatAltitude(value, focus)
            is WearHikingReadingValue.TripDistance -> formatTripDistance(value, focus)
            WearHikingReadingValue.NoFix -> WearHikingReadingText(
                shortText = NO_VALUE,
                contentDescription = resources.getString(noValueDescription(reading), labelOf(reading)),
                icon = iconOf(reading),
                focus = focus,
            )
            WearHikingReadingValue.Unavailable -> WearHikingReadingText(
                shortText = resources.getString(R.string.wear_hiking_unavailable_short),
                contentDescription = resources.getString(R.string.wear_hiking_pressure_unavailable_a11y),
                icon = iconOf(reading),
                focus = focus,
            )
        }
    }

    private fun formatSunEvent(
        value: WearHikingReadingValue.SunEvent,
        focus: TouristMetricType,
    ): WearHikingReadingText {
        val time = timeFormatter.formatTime(value.atMillis, unitSystem)
        val description = if (value.isSunset) R.string.wear_hiking_sunset_a11y else R.string.wear_hiking_sunrise_a11y
        val icon = if (value.isSunset) R.drawable.ic_complication_sunset else R.drawable.ic_complication_sunrise
        return WearHikingReadingText(time, resources.getString(description, time), icon, focus)
    }

    private fun formatSunPolar(
        value: WearHikingReadingValue.SunPolar,
        focus: TouristMetricType,
    ): WearHikingReadingText =
        if (value.isPolarDay) {
            WearHikingReadingText(
                shortText = resources.getString(R.string.wear_hiking_polar_day_short),
                contentDescription = resources.getString(R.string.wear_tourist_sun_polar_day),
                icon = R.drawable.ic_complication_sunset,
                focus = focus,
            )
        } else {
            WearHikingReadingText(
                shortText = resources.getString(R.string.wear_hiking_polar_night_short),
                contentDescription = resources.getString(R.string.wear_tourist_sun_polar_night),
                icon = R.drawable.ic_complication_sunrise,
                focus = focus,
            )
        }

    private fun formatPressure(
        value: WearHikingReadingValue.Pressure,
        focus: TouristMetricType,
    ): WearHikingReadingText {
        val number = if (isMetric) {
            decimal(value.hectopascals.toDouble(), decimals = 0)
        } else {
            decimal(WearUnitScale.hpaToInHg(value.hectopascals.toDouble()), decimals = INHG_DECIMALS)
        }
        val unit = unitString(R.string.wear_tourist_unit_hpa, R.string.wear_tourist_unit_inhg)
        val description = when (value.trend) {
            null -> R.string.wear_hiking_pressure_a11y
            WearPressureTrend.RISING -> R.string.wear_hiking_pressure_rising_a11y
            WearPressureTrend.STEADY -> R.string.wear_hiking_pressure_steady_a11y
            WearPressureTrend.FALLING -> R.string.wear_hiking_pressure_falling_a11y
        }
        return WearHikingReadingText(
            shortText = number + value.trend?.let(::arrowOf).orEmpty(),
            contentDescription = resources.getString(description, "$number $unit"),
            icon = R.drawable.ic_complication_pressure,
            focus = focus,
        )
    }

    private fun formatAltitude(
        value: WearHikingReadingValue.Altitude,
        focus: TouristMetricType,
    ): WearHikingReadingText {
        val amount = if (isMetric) value.metres else WearUnitScale.metresToFeet(value.metres)
        val number = String.format(Locale.getDefault(), "%d", amount.roundToInt())
        val unit = unitString(R.string.wear_tourist_unit_meters, R.string.wear_tourist_unit_feet)
        val prefix = if (value.approximate) APPROXIMATE_PREFIX else ""
        val description = if (value.approximate) {
            R.string.wear_hiking_altitude_approx_a11y
        } else {
            R.string.wear_hiking_altitude_a11y
        }
        return WearHikingReadingText(
            shortText = "$prefix$number$unit",
            contentDescription = resources.getString(description, "$number $unit"),
            icon = R.drawable.ic_complication_altitude,
            focus = focus,
        )
    }

    private fun formatTripDistance(
        value: WearHikingReadingValue.TripDistance,
        focus: TouristMetricType,
    ): WearHikingReadingText {
        val amount = if (isMetric) {
            WearUnitScale.metresToKilometres(value.metres)
        } else {
            WearUnitScale.metresToMiles(value.metres)
        }
        val number = when {
            amount < SMALLEST_SHOWN_DISTANCE -> "0"
            amount < WHOLE_DISTANCE_FROM -> decimal(amount, decimals = 1)
            else -> decimal(amount, decimals = 0)
        }
        val unit = unitString(R.string.wear_tourist_unit_km, R.string.wear_tourist_unit_miles)
        return WearHikingReadingText(
            shortText = "$number$unit",
            contentDescription = resources.getString(R.string.wear_hiking_trip_distance_a11y, "$number $unit"),
            icon = R.drawable.ic_complication_trip_distance,
            focus = focus,
        )
    }

    private fun labelOf(reading: WearHikingReading): String = resources.getString(
        when (reading) {
            WearHikingReading.SUN -> R.string.wear_hiking_label_sun
            WearHikingReading.PRESSURE -> R.string.wear_hiking_label_pressure
            WearHikingReading.ALTITUDE -> R.string.wear_hiking_label_altitude
            WearHikingReading.TRIP_DISTANCE -> R.string.wear_hiking_label_trip_distance
        },
    )

    /** Only the sun waits for a position; the barometer readings wait for a sample. */
    @StringRes
    private fun noValueDescription(reading: WearHikingReading): Int =
        if (reading == WearHikingReading.SUN) R.string.wear_hiking_no_fix_a11y else R.string.wear_hiking_no_reading_a11y

    private fun unitString(@StringRes metric: Int, @StringRes imperial: Int): String =
        resources.getString(if (isMetric) metric else imperial)

    private fun decimal(value: Double, decimals: Int): String =
        String.format(Locale.getDefault(), "%.${decimals}f", value)

    private fun arrowOf(trend: WearPressureTrend): String = when (trend) {
        WearPressureTrend.RISING -> "↑"
        WearPressureTrend.STEADY -> "→"
        WearPressureTrend.FALLING -> "↓"
    }

    companion object {

        /** The tap opens Tourist on the metric the slot shows. */
        fun focusOf(reading: WearHikingReading): TouristMetricType = when (reading) {
            WearHikingReading.SUN -> TouristMetricType.SUN_TIME
            WearHikingReading.PRESSURE -> TouristMetricType.PRESSURE
            WearHikingReading.ALTITUDE -> TouristMetricType.ALTITUDE
            WearHikingReading.TRIP_DISTANCE -> TouristMetricType.TRIP_DISTANCE
        }

        @DrawableRes
        fun iconOf(reading: WearHikingReading): Int = when (reading) {
            WearHikingReading.SUN -> R.drawable.ic_complication_sunset
            WearHikingReading.PRESSURE -> R.drawable.ic_complication_pressure
            WearHikingReading.ALTITUDE -> R.drawable.ic_complication_altitude
            WearHikingReading.TRIP_DISTANCE -> R.drawable.ic_complication_trip_distance
        }

        private const val NO_VALUE = "--"
        private const val APPROXIMATE_PREFIX = "~"
        private const val INHG_DECIMALS = 2

        // Below this a distance rounds to "0.0"; "0" reads as the empty trip it is.
        private const val SMALLEST_SHOWN_DISTANCE = 0.05
        private const val WHOLE_DISTANCE_FROM = 100.0
    }
}
