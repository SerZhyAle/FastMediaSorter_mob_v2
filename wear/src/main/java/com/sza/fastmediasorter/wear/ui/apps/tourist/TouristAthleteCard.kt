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
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material.ChipDefaults
import androidx.wear.compose.material.CompactChip
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Text
import com.sza.fastmediasorter.wear.R
import com.sza.fastmediasorter.wear.domain.tourist.TouristMetricType
import com.sza.fastmediasorter.wear.domain.tourist.WearTouristState
import com.sza.fastmediasorter.wear.ui.common.WearFitText
import com.sza.fastmediasorter.wear.ui.common.wearChordInset
import com.sza.fastmediasorter.wear.ui.common.wearEdgeAffordanceClearance
import com.sza.fastmediasorter.wear.ui.common.wearIsCompactScreen
import com.sza.fastmediasorter.wear.ui.common.wearScreenInsets
import com.sza.fastmediasorter.wear.ui.theme.WearAppTheme

private const val SHORT_LABEL_LENGTH = 3
private val SQUARE_VERTICAL_PADDING = 4.dp
private val COMPACT_ROUND_TOP_INSET = 14.dp
private val COMPACT_ROUND_BOTTOM_INSET = 8.dp
private val ROUND_BOTTOM_INSET = 12.dp
private val CHIP_TAP_VERTICAL_PADDING = 8.dp
private val CHIP_ROW_SPACING = 4.dp
private val SIDE_PADDING_MIN = 8.dp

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
    val isRound = LocalConfiguration.current.isScreenRound
    val isCompact = wearIsCompactScreen()
    val topInset = when {
        !isRound -> SQUARE_VERTICAL_PADDING
        isCompact -> COMPACT_ROUND_TOP_INSET
        else -> wearScreenInsets().calculateTopPadding()
    }
    val bottomInset = when {
        !isRound -> SQUARE_VERTICAL_PADDING
        isCompact -> COMPACT_ROUND_BOTTOM_INSET
        else -> ROUND_BOTTOM_INSET
    }
    val titleHorizontalInset = wearChordInset(topInset, clearInOriginal = true)
    val focalHorizontalInset = maxOf(SIDE_PADDING_MIN, wearEdgeAffordanceClearance())
    // CompactChip places 8 dp of transparent tap padding below its 32 dp visible pill, so the
    // visible bottom edge stands CHIP_TAP_VERTICAL_PADDING higher than bottomInset; TouristUnlockHint
    // adds the same bottom padding so both states share the same chord clearance.
    val bottomHorizontalInset = wearChordInset(
        edgeOffset = bottomInset + CHIP_TAP_VERTICAL_PADDING,
        clearInOriginal = true,
    )

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(WearAppTheme.colors.canvasBlack)
            .padding(top = topInset, bottom = bottomInset),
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
                horizontalInset = titleHorizontalInset,
            )
            AthleteFocalDisplay(
                value = metricValue,
                unit = metricUnit,
                accentColor = accentColor,
                isCompact = isCompact,
                horizontalInset = focalHorizontalInset,
            )
            AthleteControls(
                focusedMetric = state.focusedMetric,
                hasTemperatureSensor = state.hasBodyTemperatureSensor,
                isScreenLocked = isScreenLocked,
                bottomHorizontalInset = bottomHorizontalInset,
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
    horizontalInset: Dp,
) {
    WearFitText(
        text = title.uppercase(LocalConfiguration.current.locales[0]),
        style = MaterialTheme.typography.caption2.copy(
            color = accentColor,
            fontWeight = FontWeight.Bold,
        ),
        textAlign = TextAlign.Center,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = horizontalInset),
    )
}

@Composable
private fun AthleteFocalDisplay(
    value: String,
    unit: String,
    accentColor: Color,
    isCompact: Boolean,
    horizontalInset: Dp,
) {
    val valueStyle = if (isCompact) {
        MaterialTheme.typography.display2
    } else {
        MaterialTheme.typography.display1
    }
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = horizontalInset),
    ) {
        // The focal size, its line height and its weight all live in the token: WearAppTypography
        // re-sizes display1 to exactly what this card was drawn at (S3257). Compact 192 dp round
        // screens step down to display2 so title, focal readout and controls all fit vertically.
        WearFitText(
            text = value,
            style = valueStyle.copy(color = WearAppTheme.colors.athleteOnCanvas),
            textAlign = TextAlign.Center,
            sizeKey = value.length,
        )
        if (unit.isNotEmpty()) {
            WearFitText(
                text = unit,
                style = MaterialTheme.typography.caption1.copy(color = accentColor),
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun AthleteControls(
    focusedMetric: TouristMetricType,
    hasTemperatureSensor: Boolean,
    isScreenLocked: Boolean,
    bottomHorizontalInset: Dp,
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
    ) {
        if (isScreenLocked) {
            // No metric chips while locked: the lock swallows every touch, and the hint in the longer
            // languages needs their height or its last line leaves a round screen.
            TouristUnlockHint(
                modifier = Modifier.padding(
                    start = bottomHorizontalInset,
                    end = bottomHorizontalInset,
                    bottom = CHIP_TAP_VERTICAL_PADDING,
                ),
            )
        } else {
            Row(
                horizontalArrangement = Arrangement.spacedBy(CHIP_ROW_SPACING),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(horizontal = SIDE_PADDING_MIN),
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

            // Content-width chip bounded by the circular chord at its bottom edge, replacing the
            // 0.8f full-width stretch that clipped both ends on round watches.
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = bottomHorizontalInset),
                contentAlignment = Alignment.Center,
            ) {
                CompactChip(
                    onClick = onLock,
                    label = {
                        Text(
                            text = "🔒 " + stringResource(R.string.wear_tourist_lock_screen),
                            style = MaterialTheme.typography.caption3,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center,
                        )
                    },
                    colors = ChipDefaults.secondaryChipColors(),
                )
            }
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
    TouristMetricType.WAYPOINT,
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
            stringResource(R.string.wear_tourist_metric_steps).lowercase(LocalConfiguration.current.locales[0]),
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
        TouristMetricType.WAYPOINT,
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
