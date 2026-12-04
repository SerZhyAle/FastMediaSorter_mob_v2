package com.sza.fastmediasorter.wear.ui.apps.tourist

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material.ChipDefaults
import androidx.wear.compose.material.CompactChip
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Text
import com.sza.fastmediasorter.wear.R
import com.sza.fastmediasorter.wear.domain.tourist.TouristMetricType
import com.sza.fastmediasorter.wear.domain.tourist.WearTouristState
import com.sza.fastmediasorter.wear.ui.theme.WearAppTheme
import java.util.Locale

private const val LOCK_BUTTON_WIDTH_FRACTION = 0.8f
private const val SHORT_LABEL_LENGTH = 3

private const val KMH_TO_MPH = 0.621371f
private const val METERS_TO_FEET = 3.28084
private const val METERS_TO_MILES = 0.000621371
private const val METERS_PER_KM = 1000.0

private val ATHLETE_METRICS = listOf(
    TouristMetricType.STEPS,
    TouristMetricType.TRIP_DISTANCE,
    TouristMetricType.HEART_RATE,
    TouristMetricType.SPEED,
)

/**
 * S3015: High-contrast large-digit athlete card for quick readability while running/moving.
 */
@Composable
fun TouristAthleteCard(
    state: WearTouristState,
    isMetric: Boolean,
    isScreenLocked: Boolean,
    onSelectMetric: (TouristMetricType) -> Unit,
    onLockScreen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val accentColor = when (state.focusedMetric) {
        TouristMetricType.HEART_RATE -> WearAppTheme.colors.heartRate
        TouristMetricType.SPEED -> WearAppTheme.colors.touristAccent
        TouristMetricType.STEPS -> WearAppTheme.colors.steps
        TouristMetricType.TRIP_DISTANCE -> WearAppTheme.colors.distance
        else -> WearAppTheme.colors.touristAccent
    }

    val (metricTitle, metricValue, metricUnit) = formatAthleteMetric(state, isMetric)

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(WearAppTheme.colors.canvasBlack)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween,
            modifier = Modifier.fillMaxSize(),
        ) {
            AthleteTitle(
                title = metricTitle,
                accentColor = accentColor,
            )
            AthleteFocalDisplay(
                value = metricValue,
                unit = metricUnit,
                accentColor = accentColor,
            )
            AthleteControls(
                focusedMetric = state.focusedMetric,
                hasTemperatureSensor = state.hasBodyTemperatureSensor,
                isScreenLocked = isScreenLocked,
                onSelectMetric = onSelectMetric,
                onLock = onLockScreen,
            )
        }
    }
}

/** Centred rather than laid out in a bar: on a round display a title pinned to the left is cut off. */
@Composable
private fun AthleteTitle(
    title: String,
    accentColor: Color,
) {
    Text(
        text = title.uppercase(Locale.getDefault()),
        style = MaterialTheme.typography.caption2,
        color = accentColor,
        fontWeight = FontWeight.Bold,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun AthleteFocalDisplay(
    value: String,
    unit: String,
    accentColor: Color,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        // The focal size, its line height and its weight all live in the token: WearAppTypography
        // re-sizes display1 to exactly what this card was drawn at (S3257).
        Text(
            text = value,
            style = MaterialTheme.typography.display1,
            color = WearAppTheme.colors.athleteOnCanvas,
            textAlign = TextAlign.Center,
        )
        Text(
            text = unit,
            style = MaterialTheme.typography.caption1,
            color = accentColor,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun AthleteControls(
    focusedMetric: TouristMetricType,
    hasTemperatureSensor: Boolean,
    isScreenLocked: Boolean,
    onSelectMetric: (TouristMetricType) -> Unit,
    onLock: () -> Unit,
) {
    // The temperature chip exists only where the watch can actually measure it.
    val metrics = if (hasTemperatureSensor) {
        ATHLETE_METRICS + TouristMetricType.BODY_TEMPERATURE
    } else {
        ATHLETE_METRICS
    }
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            metrics.forEach { metric ->
                val isSelected = metric == focusedMetric
                val shortLabel = athleteShortLabel(metric)
                CompactChip(
                    onClick = { onSelectMetric(metric) },
                    label = { Text(shortLabel, style = MaterialTheme.typography.caption3) },
                    colors = if (isSelected) {
                        ChipDefaults.primaryChipColors()
                    } else {
                        ChipDefaults.secondaryChipColors()
                    },
                )
            }
        }

        if (isScreenLocked) {
            TouristUnlockHint()
        } else {
            CompactChip(
                onClick = onLock,
                label = {
                    Text(
                        text = "🔒 " + stringResource(R.string.wear_tourist_lock_screen),
                        style = MaterialTheme.typography.caption3,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                },
                colors = ChipDefaults.secondaryChipColors(),
                modifier = Modifier.fillMaxWidth(LOCK_BUTTON_WIDTH_FRACTION),
            )
        }
    }
}

/** Only the athlete chips reach this; the other metrics share a three-letter cut of their name. */
private fun athleteShortLabel(metric: TouristMetricType): String = when (metric) {
    TouristMetricType.STEPS -> "STP"
    TouristMetricType.TRIP_DISTANCE -> "DST"
    TouristMetricType.HEART_RATE -> "BPM"
    TouristMetricType.SPEED -> "SPD"
    TouristMetricType.BODY_TEMPERATURE -> "TMP"
    TouristMetricType.ALTITUDE,
    TouristMetricType.COMPASS,
    TouristMetricType.COORDINATES,
    TouristMetricType.SATELLITES,
    TouristMetricType.SUN_TIME,
    TouristMetricType.PRESSURE,
    TouristMetricType.BAROMETRIC_ALTITUDE,
    TouristMetricType.ELEVATION_GAIN_LOSS,
    TouristMetricType.SLOPE,
    TouristMetricType.ELAPSED_TIME,
    TouristMetricType.MOVING_TIME,
    TouristMetricType.AVERAGE_PACE,
    TouristMetricType.CADENCE,
    TouristMetricType.GPS_ACCURACY,
    TouristMetricType.COURSE,
    TouristMetricType.DECLINATION,
    TouristMetricType.LEVEL,
    TouristMetricType.LIGHT,
    TouristMetricType.MAGNETIC_FIELD,
    TouristMetricType.WIND,
    TouristMetricType.FEELS_LIKE,
    TouristMetricType.HUMIDITY,
    TouristMetricType.UV_INDEX,
    TouristMetricType.PRECIPITATION_PROBABILITY,
    TouristMetricType.CLOUD_COVER,
    TouristMetricType.VISIBILITY,
    -> metric.name.take(SHORT_LABEL_LENGTH)
}

/**
 * The focused metric can be any of them - it carries over from the dashboard - so every metric outside
 * the athlete set shows its shared label and value rather than a placeholder (S4146).
 */
@Composable
private fun formatAthleteMetric(
    state: WearTouristState,
    isMetric: Boolean,
): Triple<String, String, String> {
    return when (state.focusedMetric) {
        TouristMetricType.STEPS -> Triple(
            "Steps",
            "${state.stepCount}",
            stringResource(R.string.wear_tourist_metric_steps).lowercase(Locale.getDefault()),
        )
        TouristMetricType.TRIP_DISTANCE -> formatAthleteDistance(state.tripDistanceMeters, isMetric)
        TouristMetricType.HEART_RATE -> Triple(
            "Heart Rate",
            state.heartRateBpm?.toString() ?: "--",
            stringResource(R.string.wear_tourist_unit_bpm),
        )
        TouristMetricType.SPEED -> formatAthleteSpeed(state.speedKmh, isMetric)
        TouristMetricType.ALTITUDE -> formatAthleteAltitude(state.altitudeMeters, isMetric)
        TouristMetricType.BODY_TEMPERATURE -> Triple(
            "Temperature",
            state.bodyTemperatureCelsius?.let { formatDecimal(it.toDouble(), 1) } ?: "--",
            stringResource(R.string.wear_tourist_unit_celsius),
        )
        TouristMetricType.COMPASS,
        TouristMetricType.COORDINATES,
        TouristMetricType.SATELLITES,
        TouristMetricType.SUN_TIME,
        TouristMetricType.PRESSURE,
        TouristMetricType.BAROMETRIC_ALTITUDE,
        TouristMetricType.ELEVATION_GAIN_LOSS,
        TouristMetricType.SLOPE,
        TouristMetricType.ELAPSED_TIME,
        TouristMetricType.MOVING_TIME,
        TouristMetricType.AVERAGE_PACE,
        TouristMetricType.CADENCE,
        TouristMetricType.GPS_ACCURACY,
        TouristMetricType.COURSE,
        TouristMetricType.DECLINATION,
        TouristMetricType.LEVEL,
        TouristMetricType.LIGHT,
        TouristMetricType.MAGNETIC_FIELD,
        TouristMetricType.WIND,
        TouristMetricType.FEELS_LIKE,
        TouristMetricType.HUMIDITY,
        TouristMetricType.UV_INDEX,
        TouristMetricType.PRECIPITATION_PROBABILITY,
        TouristMetricType.CLOUD_COVER,
        TouristMetricType.VISIBILITY,
        -> Triple(
            touristMetricLabel(state.focusedMetric),
            touristMetricValue(state.focusedMetric, state, isMetric),
            "",
        )
    }
}

@Composable
private fun formatAthleteDistance(distMeters: Double, isMetric: Boolean): Triple<String, String, String> {
    return if (isMetric) {
        if (distMeters >= METERS_PER_KM) {
            val kilometres = formatDecimal(distMeters / METERS_PER_KM, 2)
            Triple("Distance", kilometres, stringResource(R.string.wear_tourist_unit_km))
        } else {
            Triple("Distance", "${distMeters.toInt()}", stringResource(R.string.wear_tourist_unit_meters))
        }
    } else {
        val miles = distMeters * METERS_TO_MILES
        Triple("Distance", formatDecimal(miles, 2), stringResource(R.string.wear_tourist_unit_miles))
    }
}

@Composable
private fun formatAthleteSpeed(rawSpeed: Float?, isMetric: Boolean): Triple<String, String, String> {
    val unit = stringResource(if (isMetric) R.string.wear_tourist_unit_kmh else R.string.wear_tourist_unit_mph)
    val value = when {
        rawSpeed == null -> "--"
        isMetric -> formatDecimal(rawSpeed.toDouble(), 1)
        else -> formatDecimal((rawSpeed * KMH_TO_MPH).toDouble(), 1)
    }
    return Triple("Speed", value, unit)
}

@Composable
private fun formatAthleteAltitude(rawAlt: Double?, isMetric: Boolean): Triple<String, String, String> {
    val value = when {
        rawAlt == null -> "--"
        isMetric -> "${rawAlt.toInt()}"
        else -> "${(rawAlt * METERS_TO_FEET).toInt()}"
    }
    return Triple("Altitude", value, lengthUnit(isMetric))
}
