package com.sza.fastmediasorter.wear.ui.apps.tourist

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material.ChipDefaults
import androidx.wear.compose.material.CompactChip
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Text
import com.sza.fastmediasorter.wear.R
import com.sza.fastmediasorter.wear.core.util.WearUnitScale
import com.sza.fastmediasorter.wear.domain.tourist.WearBacktrackReading
import com.sza.fastmediasorter.wear.domain.tourist.WearCardinalPoint
import com.sza.fastmediasorter.wear.domain.tourist.WearHeadingSource
import com.sza.fastmediasorter.wear.domain.tourist.WearTouristState
import com.sza.fastmediasorter.wear.ui.theme.WearAppTheme
import kotlin.math.roundToInt

private val ARROW_SIZE = 64.dp
private const val ARROW_HALF_BASE_FRACTION = 0.45f
private const val ARROW_NOTCH_FRACTION = 0.35f
private const val FULL_TURN = 360f
private const val HALF_TURN = 180f
private const val LABEL_MAX_LINES = 1

/**
 * FMSAND-5665: the Waypoint hero - the active spot's name, an arrow turned towards it, the distance and
 * one detail line. It stays live under the wet-touch lock, because the lock overlay consumes input only.
 */
@Composable
fun TouristWaypointHeroView(state: WearTouristState, isMetric: Boolean, onOpenSpots: () -> Unit) {
    val waypoint = state.waypoint
    val active = waypoint.active
    Text(
        text = active?.label ?: stringResource(R.string.wear_tourist_metric_waypoint),
        style = MaterialTheme.typography.caption2,
        color = WearAppTheme.colors.touristAccent,
        maxLines = LABEL_MAX_LINES,
        overflow = TextOverflow.Ellipsis,
    )
    val reading = waypoint.reading
    when {
        active == null -> WaypointNote(stringResource(R.string.wear_tourist_spot_empty))
        reading == null -> WaypointNote(stringResource(R.string.wear_tourist_spot_no_fix))
        else -> WaypointReading(label = active.label, reading = reading, isMetric = isMetric)
    }
    CompactChip(
        onClick = onOpenSpots,
        label = {
            Text(
                text = stringResource(R.string.wear_tourist_action_spots),
                style = MaterialTheme.typography.caption2,
            )
        },
        colors = ChipDefaults.secondaryChipColors(),
    )
}

@Composable
private fun WaypointReading(label: String, reading: WearBacktrackReading, isMetric: Boolean) {
    val distance = formatDistanceText(reading.distanceMeters, isMetric)
    val bearing = reading.bearingTrueDegrees.roundToInt()
    val cardinal = cardinalPointLabel(WearCardinalPoint.fromDegrees(reading.bearingTrueDegrees))
    val description = stringResource(R.string.wear_tourist_spot_a11y, label, distance, bearing, cardinal)
    val arrow = reading.arrowDegrees
    if (arrow != null) {
        WaypointArrow(
            targetDegrees = arrow,
            modifier = Modifier.semantics { contentDescription = description },
        )
    } else {
        // No trustworthy heading: an arrow would point somewhere arbitrary, so the bearing is spelt out.
        Text(
            text = "$bearing° $cardinal",
            style = MaterialTheme.typography.title3,
            color = MaterialTheme.colors.onSurface,
            modifier = Modifier.semantics { contentDescription = description },
        )
    }
    Text(
        text = distance,
        style = MaterialTheme.typography.title2,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colors.onSurface,
    )
    waypointDetail(reading, isMetric)?.let { WaypointNote(it) }
}

@Composable
private fun waypointDetail(reading: WearBacktrackReading, isMetric: Boolean): String? {
    val delta = reading.elevationDeltaMeters
    return when {
        delta != null -> {
            val value = if (isMetric) delta else WearUnitScale.metresToFeet(delta)
            "${formatDecimal(value, 0, signed = true)} ${lengthUnit(isMetric)}"
        }
        reading.calibrationAdvised -> stringResource(R.string.wear_tourist_spot_calibrate)
        reading.headingSource == WearHeadingSource.COURSE -> stringResource(R.string.wear_tourist_spot_course)
        else -> null
    }
}

@Composable
private fun WaypointNote(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.caption2,
        color = MaterialTheme.colors.onSurfaceVariant,
        textAlign = TextAlign.Center,
    )
}

/**
 * The arrow turns by the shortest way: a raw 350 to 10 degree change would otherwise spin it almost a
 * full turn backwards, which reads as the target swapping sides.
 */
@Composable
private fun WaypointArrow(targetDegrees: Float, modifier: Modifier = Modifier) {
    val unwrapper = remember { AngleUnwrapper() }
    val rotation by animateFloatAsState(targetValue = unwrapper.next(targetDegrees), label = "waypointArrow")
    val arrowColor = WearAppTheme.colors.touristAccent
    // The canvas redraws at compass sensor rate, so the path is reused instead of allocated per frame.
    val path = remember { Path() }
    Canvas(modifier = modifier.size(ARROW_SIZE)) {
        val centre = Offset(size.width / 2f, size.height / 2f)
        val radius = size.minDimension / 2f
        val halfBase = radius * ARROW_HALF_BASE_FRACTION
        path.reset()
        path.moveTo(centre.x, centre.y - radius)
        path.lineTo(centre.x + halfBase, centre.y + radius)
        path.lineTo(centre.x, centre.y + radius * ARROW_NOTCH_FRACTION)
        path.lineTo(centre.x - halfBase, centre.y + radius)
        path.close()
        rotate(degrees = rotation, pivot = centre) {
            drawPath(path = path, color = arrowColor)
        }
    }
}

/** Keeps the animated angle continuous across the 0/360 seam by always taking the shorter way round. */
private class AngleUnwrapper {
    private var last = Float.NaN

    fun next(target: Float): Float {
        if (last.isNaN()) {
            last = target
            return target
        }
        val delta = ((target - last) % FULL_TURN + FULL_TURN + HALF_TURN) % FULL_TURN - HALF_TURN
        last += delta
        return last
    }
}
