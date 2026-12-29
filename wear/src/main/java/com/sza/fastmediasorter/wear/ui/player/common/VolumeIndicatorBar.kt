package com.sza.fastmediasorter.wear.ui.player.common

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Text
import com.sza.fastmediasorter.wear.R
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin

private val VOLUME_BAR_HEIGHT = 4.dp
private val VOLUME_BAR_VERTICAL_PADDING = 6.dp
private const val VOLUME_BAR_CORNER_PERCENT = 50
private const val SIDE_BAR_HEIGHT_FRACTION = 0.4f
private val SIDE_BAR_EDGE_PADDING = 4.dp
private const val RESTING_ALPHA = 0.45f
private val SIDE_BAR_WIDTH = 4.dp
private const val SIDE_TRACK_ALPHA = 0.6f
private const val HALF_TURN_DEGREES = 180f

/**
 * S2140: the current media volume, drawn and never changed here.
 *
 * Read-only on purpose - the owner asked to *see* the level before starting a file so the watch cannot
 * suddenly shout, not to gain a second place to set it. Volume stays the player's to change (the bezel)
 * and the watch's own buttons'; a slider here would put a third owner on one system value.
 *
 * [max] of zero renders an empty track rather than dividing by it: a device that reports no scale yet
 * is a real state on first composition, and an empty bar reads as "not known" instead of "silent".
 */
@Composable
internal fun VolumeIndicatorBar(
    level: Int,
    max: Int,
    modifier: Modifier = Modifier
) {
    val readout = stringResource(R.string.wear_audio_volume_level, level, max)
    val filled = if (max > 0) (level.toFloat() / max).coerceIn(0f, 1f) else 0f
    val shape = RoundedCornerShape(percent = VOLUME_BAR_CORNER_PERCENT)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = VOLUME_BAR_VERTICAL_PADDING)
            // One description for the pair: a screen reader that read the bar and the digits separately
            // would say the same number twice.
            .semantics(mergeDescendants = true) { contentDescription = readout },
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = readout,
            style = MaterialTheme.typography.caption3,
            color = Color.Gray,
            textAlign = TextAlign.Center
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(VOLUME_BAR_HEIGHT)
                .clip(shape)
                .background(Color.DarkGray)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(filled)
                    .height(VOLUME_BAR_HEIGHT)
                    .clip(shape)
                    .background(MaterialTheme.colors.primary)
            )
        }
    }
}

/**
 * S2477: vertical side bar for volume on Wear OS screens, pinned to one edge of the screen.
 * Replaces the list-item volume header to keep file lists uncluttered on round watch displays.
 *
 * S2802: [atStartEdge] and [isChanging] both default to what this drew before it had them, so a
 * screen that keeps the transient right-hand bar needs no change. On a screen where the bar is
 * permanent, [isChanging] is what still tells a bezel step apart from rest - the bar is dimmed
 * while nothing is being adjusted rather than removed.
 *
 * Declared on [BoxScope] because the edge has to be chosen with `align` and nothing else can do it:
 * the bar wraps its own 4 dp width, so a `contentAlignment` set inside it aligns nothing horizontally,
 * and a wrap-width child with no alignment is placed by the parent Box at the start edge - which is
 * how Browse drew its right-hand bar on the left on a Galaxy Watch 7 (device run 2026-09-11). Filling
 * the width instead would lay a merged-semantics node across the whole screen.
 */
@Composable
internal fun BoxScope.VolumeIndicatorSideBar(
    level: Int,
    max: Int,
    modifier: Modifier = Modifier,
    atStartEdge: Boolean = false,
    isChanging: Boolean = true
) {
    val readout = stringResource(R.string.wear_audio_volume_level, level, max)
    val filled = if (max > 0) (level.toFloat() / max).coerceIn(0f, 1f) else 0f
    val emphasis = if (isChanging) 1f else RESTING_ALPHA
    val isRound = LocalConfiguration.current.isScreenRound

    Box(
        modifier = modifier
            .align(if (atStartEdge) Alignment.CenterStart else Alignment.CenterEnd)
            // The arc places itself by its own height; only the straight bar needs a column to centre in.
            .then(if (isRound) Modifier else Modifier.fillMaxHeight())
            .padding(
                start = if (atStartEdge) SIDE_BAR_EDGE_PADDING else 0.dp,
                end = if (atStartEdge) 0.dp else SIDE_BAR_EDGE_PADDING
            )
            .alpha(emphasis)
            .semantics(mergeDescendants = true) { contentDescription = readout },
        contentAlignment = Alignment.Center
    ) {
        if (isRound) {
            VolumeArc(filled = filled, atStartEdge = atStartEdge)
        } else {
            VolumeStraightBar(filled = filled)
        }
    }
}

@Composable
private fun VolumeStraightBar(filled: Float) {
    val shape = RoundedCornerShape(percent = VOLUME_BAR_CORNER_PERCENT)
    Box(
        modifier = Modifier
            .width(SIDE_BAR_WIDTH)
            .fillMaxHeight(SIDE_BAR_HEIGHT_FRACTION)
            .clip(shape)
            .background(Color.DarkGray.copy(alpha = SIDE_TRACK_ALPHA))
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(filled)
                .clip(shape)
                .background(MaterialTheme.colors.primary)
                .align(Alignment.BottomCenter)
        )
    }
}

/**
 * FMSAND-6099: the side bar on round glass, where a straight one has both ends outside the circle. The arc
 * shares the screen's centre and is as tall as the straight bar; it fills from the bottom on either side.
 */
@Composable
private fun VolumeArc(filled: Float, atStartEdge: Boolean) {
    val configuration = LocalConfiguration.current
    val screenRadius = configuration.screenWidthDp.dp / 2
    val radius = screenRadius - SIDE_BAR_EDGE_PADDING - SIDE_BAR_WIDTH / 2
    val halfSweep = asin((screenRadius * SIDE_BAR_HEIGHT_FRACTION / radius).coerceAtMost(1f))
    val halfSweepDegrees = Math.toDegrees(halfSweep.toDouble()).toFloat()
    // Only the arc's own bounds, so the merged-semantics node does not spread across the screen.
    val boundsWidth = radius * (1f - cos(halfSweep)) + SIDE_BAR_WIDTH
    val boundsHeight = radius * sin(halfSweep) * 2 + SIDE_BAR_WIDTH
    val trackColor = Color.DarkGray.copy(alpha = SIDE_TRACK_ALPHA)
    val fillColor = MaterialTheme.colors.primary

    Canvas(modifier = Modifier.size(width = boundsWidth, height = boundsHeight)) {
        val radiusPx = radius.toPx()
        val stroke = Stroke(width = SIDE_BAR_WIDTH.toPx(), cap = StrokeCap.Round)
        val centerX = if (atStartEdge) stroke.width / 2 + radiusPx else size.width - stroke.width / 2 - radiusPx
        val topLeft = Offset(centerX - radiusPx, size.height / 2 - radiusPx)
        val arcSize = Size(radiusPx * 2, radiusPx * 2)
        // Angles run clockwise from three o'clock, so the two edges climb in opposite directions.
        val bottomAngle = if (atStartEdge) HALF_TURN_DEGREES - halfSweepDegrees else halfSweepDegrees
        val climb = if (atStartEdge) halfSweepDegrees * 2 else -halfSweepDegrees * 2
        drawArc(trackColor, bottomAngle, climb, useCenter = false, topLeft = topLeft, size = arcSize, style = stroke)
        if (filled > 0f) {
            drawArc(
                color = fillColor,
                startAngle = bottomAngle,
                sweepAngle = climb * filled,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = stroke
            )
        }
    }
}

/**
 * S2140: the media volume as one screen read it, at the moment it was shown.
 *
 * Deliberately a snapshot and not a live feed - strategic section 2 rules out subscribing to system
 * volume changes, so this carries no promise of tracking a change made elsewhere while the screen sits
 * open. It is a warning before playback starts, not a meter.
 */
data class VolumeReadout(
    val level: Int = 0,
    val max: Int = 0
)
