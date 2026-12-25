package com.sza.fastmediasorter.ui.tourist.helpers

import android.content.Context
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.model.tourist.DaylightPhase
import com.sza.fastmediasorter.domain.model.tourist.DaylightStatus
import com.sza.fastmediasorter.domain.model.tourist.PolarSolarState
import com.sza.fastmediasorter.domain.model.tourist.TouristDashboardState
import com.sza.fastmediasorter.domain.model.tourist.TurnBackHint
import com.sza.fastmediasorter.ui.tourist.helpers.TouristTileValueFormatter.Companion.NO_VALUE
import com.sza.fastmediasorter.ui.tourist.helpers.TouristTileValueFormatter.TileValue

/**
 * FMSAND-5667: content builder for the Tourist Sun Time tile and focused Hero card.
 */
class TouristSunTileContentBuilder(
    private val context: Context,
    private val formatter: TouristTileValueFormatter,
) {

    fun sunTime(state: TouristDashboardState): TouristTileContent {
        val daylight = state.daylight
        return when {
            daylight == null -> noFixContent(state)
            daylight.polarState == PolarSolarState.POLAR_DAY -> polarDayContent()
            daylight.polarState == PolarSolarState.POLAR_NIGHT -> polarNightContent(daylight)
            else -> normalContent(daylight)
        }
    }

    private fun noFixContent(state: TouristDashboardState): TouristTileContent {
        val status = string(locationStatusRes(state))
        return tileContent(
            context = context,
            iconRes = R.drawable.ic_sunrise,
            labelRes = R.string.tourist_tile_sun_time,
            reading = TileValue(NO_VALUE, ""),
            detail = status,
            backgroundRes = R.color.tourist_tile_bg_sun_time,
        ).copy(tileSubtitle = status)
    }

    private fun polarDayContent(): TouristTileContent = tileContent(
        context = context,
        iconRes = R.drawable.ic_sunrise,
        labelRes = R.string.tourist_tile_sun_time,
        reading = TileValue(string(R.string.tourist_sun_polar_day), ""),
        detail = string(R.string.tourist_sun_polar_day_detail),
        backgroundRes = R.color.tourist_tile_bg_sun_time,
    )

    private fun polarNightContent(daylight: DaylightStatus): TouristTileContent {
        val twilightLine = buildTwilightLine(daylight)
        val detail = listOfNotNull(
            string(R.string.tourist_sun_polar_night_detail),
            twilightLine,
        ).joinToString(LINE_SEPARATOR)
        return tileContent(
            context = context,
            iconRes = R.drawable.ic_sunset,
            labelRes = R.string.tourist_tile_sun_time,
            reading = TileValue(string(R.string.tourist_sun_polar_night), ""),
            detail = detail,
            backgroundRes = R.color.tourist_tile_bg_sun_time,
        ).copy(tileSubtitle = twilightLine)
    }

    private fun normalContent(daylight: DaylightStatus): TouristTileContent {
        val sunrise = formatter.clockTime(daylight.sunriseMillis)
        val sunset = formatter.clockTime(daylight.sunsetMillis)
        val nextSunrise = formatter.clockTime(daylight.nextSunriseMillis ?: daylight.sunriseMillis)
        val primary = if (daylight.isDaylight) {
            TileValue(sunset, string(R.string.tourist_sunset))
        } else {
            TileValue(nextSunrise, string(R.string.tourist_sunrise))
        }
        val iconRes = if (daylight.isDaylight) R.drawable.ic_sunset else R.drawable.ic_sunrise
        val headline = buildHeadline(daylight)
        val duskSunriseLine = if (daylight.phase == DaylightPhase.CIVIL_TWILIGHT_DUSK) {
            daylight.countdownMillis?.let {
                context.getString(R.string.tourist_sun_countdown_to_sunrise, formatCountdown(it))
            }
        } else {
            null
        }
        val sunTimesLine = context.getString(R.string.tourist_detail_sun_time, sunrise, sunset)
        val twilightLine = buildTwilightLine(daylight)
        val turnBackLine = buildTurnBackLine(daylight.turnBackHint)
        val detail = listOfNotNull(
            headline,
            duskSunriseLine,
            sunTimesLine,
            twilightLine,
            turnBackLine,
        ).joinToString(LINE_SEPARATOR)

        return tileContent(
            context = context,
            iconRes = iconRes,
            labelRes = R.string.tourist_tile_sun_time,
            reading = primary,
            detail = detail,
            backgroundRes = R.color.tourist_tile_bg_sun_time,
        ).copy(
            tileSubtitle = headline,
            isLowLightCue = daylight.isLowLight,
        )
    }

    private fun buildHeadline(daylight: DaylightStatus): String? = when (daylight.phase) {
        DaylightPhase.DAYLIGHT -> daylight.countdownMillis?.let { millis ->
            val formatted = formatCountdown(millis)
            if (daylight.isLowLight) {
                context.getString(R.string.tourist_sun_low_light_sunset, formatted)
            } else {
                context.getString(R.string.tourist_sun_countdown_to_sunset, formatted)
            }
        }
        DaylightPhase.CIVIL_TWILIGHT_DUSK -> {
            val remaining = daylight.remainingCivilTwilightMillis?.let(::formatCountdown)
            if (remaining != null) {
                context.getString(R.string.tourist_sun_low_light_dusk, remaining)
            } else {
                string(R.string.tourist_sun_low_light_continuous)
            }
        }
        DaylightPhase.CIVIL_TWILIGHT_DAWN -> daylight.countdownMillis?.let { millis ->
            context.getString(R.string.tourist_sun_first_light_countdown, formatCountdown(millis))
        }
        DaylightPhase.NIGHT -> daylight.countdownMillis?.let { millis ->
            context.getString(R.string.tourist_sun_countdown_to_sunrise, formatCountdown(millis))
        }
        DaylightPhase.POLAR_DAY, DaylightPhase.POLAR_NIGHT -> null
    }

    private fun buildTwilightLine(daylight: DaylightStatus): String? {
        val dawn = daylight.civilDawnMillis
        val dusk = daylight.civilDuskMillis
        return when {
            dawn != null && dusk != null -> context.getString(
                R.string.tourist_sun_twilight_detail,
                formatter.clockTime(dawn),
                formatter.clockTime(dusk),
            )
            daylight.polarState == PolarSolarState.NORMAL && (dawn == null || dusk == null) ->
                string(R.string.tourist_sun_twilight_continuous_detail)
            else -> null
        }
    }

    private fun buildTurnBackLine(hint: TurnBackHint?): String? = when (hint) {
        is TurnBackHint.TurnBackBy -> context.getString(
            R.string.tourist_sun_turn_back_by,
            formatter.clockTime(hint.turnBackMillis),
        )
        is TurnBackHint.PastTurnBack -> context.getString(
            R.string.tourist_sun_turn_back_past,
            formatter.clockTime(hint.turnBackMillis),
        )
        null -> null
    }

    private fun formatCountdown(millis: Long): String {
        val safeMillis = millis.coerceAtLeast(0L)
        return if (safeMillis < MILLIS_PER_MINUTE) {
            string(R.string.tourist_sun_less_than_minute)
        } else {
            val totalMinutes = (safeMillis + ROUND_HALF_MINUTE_MS) / MILLIS_PER_MINUTE
            val hours = totalMinutes / MINUTES_PER_HOUR
            val minutes = totalMinutes % MINUTES_PER_HOUR
            if (hours > 0L) {
                context.getString(R.string.tourist_sun_hours_minutes, hours, minutes)
            } else {
                context.getString(R.string.tourist_sun_minutes_only, minutes)
            }
        }
    }

    private fun string(res: Int): String = context.getString(res)

    private companion object {
        const val MILLIS_PER_MINUTE = 60_000L
        const val ROUND_HALF_MINUTE_MS = 30_000L
        const val MINUTES_PER_HOUR = 60L
        const val LINE_SEPARATOR = "\n"
    }
}
