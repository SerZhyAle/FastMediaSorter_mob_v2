package com.sza.fastmediasorter.wear.ui.apps.tourist

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Text
import com.sza.fastmediasorter.wear.R
import com.sza.fastmediasorter.wear.domain.tourist.WearDaylightPhase
import com.sza.fastmediasorter.wear.domain.tourist.WearDaylightStatus
import com.sza.fastmediasorter.wear.domain.tourist.WearPolarSolarState
import com.sza.fastmediasorter.wear.domain.tourist.WearTouristState
import com.sza.fastmediasorter.wear.domain.tourist.WearTurnBackHint
import com.sza.fastmediasorter.wear.ui.common.LocalWearDateTimeFormatter
import com.sza.fastmediasorter.wear.ui.common.LocalWearUnitSystem
import com.sza.fastmediasorter.wear.ui.theme.WearAppTheme

private val SUN_TIMES_GAP = 12.dp
private val HERO_TEXT_H_PADDING = 4.dp
private const val DETAIL_MAX_LINES = 2
private const val NO_CLOCK_TIME = "--:--"

/**
 * FMSAND-5667: focused Wear OS Sun Time hero view showing remaining daylight countdown,
 * sunrise/sunset clock times, civil twilight first/last light, polar states, and turn-back hint.
 */
@Composable
fun TouristSunHeroView(state: WearTouristState) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = HERO_TEXT_H_PADDING)
            .semantics(mergeDescendants = true) {},
    ) {
        Text(
            text = stringResource(R.string.wear_tourist_metric_sun),
            style = MaterialTheme.typography.caption2,
            color = WearAppTheme.colors.touristAccent,
        )
        val daylight = state.daylight
        when {
            daylight == null -> Text(
                text = stringResource(coordinatesMissingTextRes(state)),
                style = MaterialTheme.typography.body1,
                color = MaterialTheme.colors.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            daylight.polarState == WearPolarSolarState.POLAR_DAY -> PolarSunContent(
                titleRes = R.string.wear_tourist_sun_polar_day,
                detailRes = R.string.wear_tourist_sun_polar_day_detail,
                daylight = daylight,
            )
            daylight.polarState == WearPolarSolarState.POLAR_NIGHT -> PolarSunContent(
                titleRes = R.string.wear_tourist_sun_polar_night,
                detailRes = R.string.wear_tourist_sun_polar_night_detail,
                daylight = daylight,
            )
            else -> NormalSunContent(daylight)
        }
    }
}

@Composable
private fun PolarSunContent(
    titleRes: Int,
    detailRes: Int,
    daylight: WearDaylightStatus,
) {
    Text(
        text = stringResource(titleRes),
        style = MaterialTheme.typography.title3,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colors.onSurface,
        textAlign = TextAlign.Center,
    )
    Text(
        text = stringResource(detailRes),
        style = MaterialTheme.typography.caption3,
        color = MaterialTheme.colors.onSurfaceVariant,
        textAlign = TextAlign.Center,
        maxLines = DETAIL_MAX_LINES,
        overflow = TextOverflow.Ellipsis,
    )
    val dawn = daylight.civilDawnMillis
    val dusk = daylight.civilDuskMillis
    if (dawn != null && dusk != null) {
        CivilTwilightLine(dawnMillis = dawn, duskMillis = dusk)
    }
}

@Composable
private fun NormalSunContent(daylight: WearDaylightStatus) {
    SunCountdownBlock(daylight)
    SunriseSunsetRow(daylight.sunriseMillis, daylight.sunsetMillis)
    val dawn = daylight.civilDawnMillis
    val dusk = daylight.civilDuskMillis
    if (dawn != null && dusk != null) {
        CivilTwilightLine(dawnMillis = dawn, duskMillis = dusk)
    } else {
        Text(
            text = stringResource(R.string.wear_tourist_sun_low_light_continuous),
            style = MaterialTheme.typography.caption3,
            color = MaterialTheme.colors.onSurfaceVariant,
            textAlign = TextAlign.Center,
            maxLines = DETAIL_MAX_LINES,
            overflow = TextOverflow.Ellipsis,
        )
    }
    daylight.turnBackHint?.let { TurnBackHintLine(it) }
}

@Composable
private fun SunCountdownBlock(daylight: WearDaylightStatus) {
    when (daylight.phase) {
        WearDaylightPhase.DAYLIGHT -> daylight.countdownMillis?.let { millis ->
            val formatted = formatSunCountdownText(millis)
            val text = if (daylight.isLowLight) {
                stringResource(R.string.wear_tourist_sun_low_light_sunset, formatted)
            } else {
                stringResource(R.string.wear_tourist_sun_to_sunset, formatted)
            }
            Text(
                text = text,
                style = if (daylight.isLowLight) MaterialTheme.typography.body2 else MaterialTheme.typography.body1,
                fontWeight = FontWeight.Bold,
                color = if (daylight.isLowLight) WearAppTheme.colors.sunset else MaterialTheme.colors.onSurface,
                textAlign = TextAlign.Center,
                maxLines = DETAIL_MAX_LINES,
                overflow = TextOverflow.Ellipsis,
            )
        }
        WearDaylightPhase.CIVIL_TWILIGHT_DUSK -> {
            val remaining = daylight.remainingCivilTwilightMillis?.let { formatSunCountdownText(it) }
            val duskText = if (remaining != null) {
                stringResource(R.string.wear_tourist_sun_low_light_dusk, remaining)
            } else {
                stringResource(R.string.wear_tourist_sun_low_light_continuous)
            }
            Text(
                text = duskText,
                style = MaterialTheme.typography.body2,
                fontWeight = FontWeight.Bold,
                color = WearAppTheme.colors.sunset,
                textAlign = TextAlign.Center,
                maxLines = DETAIL_MAX_LINES,
                overflow = TextOverflow.Ellipsis,
            )
            daylight.countdownMillis?.let { millis ->
                Text(
                    text = stringResource(R.string.wear_tourist_sun_to_sunrise, formatSunCountdownText(millis)),
                    style = MaterialTheme.typography.caption3,
                    color = MaterialTheme.colors.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
        }
        WearDaylightPhase.CIVIL_TWILIGHT_DAWN, WearDaylightPhase.NIGHT -> daylight.countdownMillis?.let { millis ->
            Text(
                text = stringResource(R.string.wear_tourist_sun_to_sunrise, formatSunCountdownText(millis)),
                style = MaterialTheme.typography.body1,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colors.onSurface,
                textAlign = TextAlign.Center,
                maxLines = DETAIL_MAX_LINES,
                overflow = TextOverflow.Ellipsis,
            )
        }
        WearDaylightPhase.POLAR_DAY, WearDaylightPhase.POLAR_NIGHT -> Unit
    }
}

@Composable
private fun SunriseSunsetRow(sunriseMillis: Long?, sunsetMillis: Long?) {
    val formatter = LocalWearDateTimeFormatter.current
    val system = LocalWearUnitSystem.current
    val sunriseStr = sunriseMillis?.let { formatter.formatTime(it, system) } ?: NO_CLOCK_TIME
    val sunsetStr = sunsetMillis?.let { formatter.formatTime(it, system) } ?: NO_CLOCK_TIME
    Row(
        horizontalArrangement = Arrangement.spacedBy(SUN_TIMES_GAP),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = stringResource(R.string.wear_tourist_sunrise),
                style = MaterialTheme.typography.caption3,
                color = WearAppTheme.colors.sunrise,
            )
            Text(sunriseStr, style = MaterialTheme.typography.body2, fontWeight = FontWeight.Bold)
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = stringResource(R.string.wear_tourist_sunset),
                style = MaterialTheme.typography.caption3,
                color = WearAppTheme.colors.sunset,
            )
            Text(sunsetStr, style = MaterialTheme.typography.body2, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun CivilTwilightLine(dawnMillis: Long, duskMillis: Long) {
    val formatter = LocalWearDateTimeFormatter.current
    val system = LocalWearUnitSystem.current
    Text(
        text = stringResource(
            R.string.wear_tourist_sun_twilight_short,
            formatter.formatTime(dawnMillis, system),
            formatter.formatTime(duskMillis, system),
        ),
        style = MaterialTheme.typography.caption3,
        color = MaterialTheme.colors.onSurfaceVariant,
        textAlign = TextAlign.Center,
        maxLines = DETAIL_MAX_LINES,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun TurnBackHintLine(hint: WearTurnBackHint) {
    val formatter = LocalWearDateTimeFormatter.current
    val system = LocalWearUnitSystem.current
    val timeStr = formatter.formatTime(hint.turnBackMillis, system)
    val isPast = hint is WearTurnBackHint.PastTurnBack
    val text = stringResource(
        if (isPast) R.string.wear_tourist_sun_turn_back_past else R.string.wear_tourist_sun_turn_back_by,
        timeStr,
    )
    Text(
        text = text,
        style = MaterialTheme.typography.caption3,
        fontWeight = if (isPast) FontWeight.Bold else FontWeight.Normal,
        color = if (isPast) WearAppTheme.colors.sunset else MaterialTheme.colors.onSurface,
        textAlign = TextAlign.Center,
        maxLines = DETAIL_MAX_LINES,
        overflow = TextOverflow.Ellipsis,
    )
}
