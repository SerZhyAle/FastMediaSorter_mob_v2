package com.sza.fastmediasorter.domain.util

import com.sza.fastmediasorter.domain.model.tourist.DaylightPhase
import com.sza.fastmediasorter.domain.model.tourist.DaylightStatus
import com.sza.fastmediasorter.domain.model.tourist.PolarSolarState
import com.sza.fastmediasorter.domain.model.tourist.TurnBackHint
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin
import kotlin.math.tan

/**
 * S2922/FMSAND-5667: pure offline astronomical calculator for solar events (sunrise, sunset,
 * civil twilight, daylight countdown, and out-and-back turn-back hints) based on the NOAA Solar
 * Position Algorithm.
 *
 * The literals are the algorithm's published coefficients; they stay inline so each line can be
 * checked against the reference formula, which named constants would hide.
 */
@Suppress("MagicNumber")
object SolarCalculator {

    private const val OFFICIAL_ZENITH = 90.83333333333333
    private const val CIVIL_TWILIGHT_ZENITH = 96.0
    private const val LOW_LIGHT_THRESHOLD_MS = 60L * 60_000L
    private const val LIGHTS_SHORTCUT_THRESHOLD_MS = 30L * 60_000L
    private const val MAX_LATITUDE = 89.999

    private sealed interface SunEvent {
        data class Time(val utcHour: Double) : SunEvent
        data object AlwaysAbove : SunEvent
        data object AlwaysBelow : SunEvent
    }

    private data class PhaseTiming(
        val phase: DaylightPhase,
        val nextSunriseMillis: Long?,
        val nextCivilDawnMillis: Long?,
        val countdownMillis: Long?,
        val remainingCivilTwilightMillis: Long?,
    )

    data class SolarTimes(
        val sunriseMillis: Long?,
        val sunsetMillis: Long?,
        val isDaylight: Boolean,
    )

    /**
     * Calculates sunrise and sunset epoch milliseconds for the given latitude, longitude, and reference time.
     */
    fun calculateSunriseSunset(
        latitude: Double,
        longitude: Double,
        timestampMillis: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): SolarTimes {
        val status = calculateDaylight(
            latitude = latitude,
            longitude = longitude,
            timestampMillis = timestampMillis,
            zoneId = zoneId,
        )
        return SolarTimes(
            sunriseMillis = status.sunriseMillis,
            sunsetMillis = status.sunsetMillis,
            isDaylight = status.isDaylight,
        )
    }

    /**
     * FMSAND-5667: calculates official sunrise/sunset, civil twilight first/last light, polar states,
     * live countdowns, low-light/Lights thresholds, and sunset-anchored out-and-back turn-back hint.
     */
    fun calculateDaylight(
        latitude: Double,
        longitude: Double,
        timestampMillis: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneId.systemDefault(),
        tripStartedAtMillis: Long? = null,
    ): DaylightStatus {
        val localDate = ZonedDateTime.ofInstant(Instant.ofEpochMilli(timestampMillis), zoneId).toLocalDate()
        val dayOfYear = localDate.dayOfYear

        val sunriseEvent = computeSunEvent(latitude, longitude, dayOfYear, OFFICIAL_ZENITH, isSunrise = true)
        val sunsetEvent = computeSunEvent(latitude, longitude, dayOfYear, OFFICIAL_ZENITH, isSunrise = false)
        val civilDawnEvent = computeSunEvent(latitude, longitude, dayOfYear, CIVIL_TWILIGHT_ZENITH, isSunrise = true)
        val civilDuskEvent = computeSunEvent(latitude, longitude, dayOfYear, CIVIL_TWILIGHT_ZENITH, isSunrise = false)

        val sunriseMillis = eventEpochMillis(sunriseEvent, localDate, zoneId)
        val sunsetMillis = eventEpochMillis(sunsetEvent, localDate, zoneId)
        val rawCivilDawn = eventEpochMillis(civilDawnEvent, localDate, zoneId)
        val rawCivilDusk = eventEpochMillis(civilDuskEvent, localDate, zoneId)

        val isPolarDay = sunriseEvent is SunEvent.AlwaysAbove || sunsetEvent is SunEvent.AlwaysAbove
        val isPolarNight = sunriseEvent is SunEvent.AlwaysBelow || sunsetEvent is SunEvent.AlwaysBelow

        return when {
            isPolarDay -> polarDayStatus()
            isPolarNight || sunriseMillis == null || sunsetMillis == null ->
                polarNightStatus(rawCivilDawn, rawCivilDusk)
            else -> {
                val civilDawnMillis = resolveWrappedCivilDawn(
                    latitude,
                    longitude,
                    localDate,
                    zoneId,
                    sunriseMillis,
                    rawCivilDawn,
                )
                val civilDuskMillis = resolveWrappedCivilDusk(
                    latitude,
                    longitude,
                    localDate,
                    zoneId,
                    sunsetMillis,
                    rawCivilDusk,
                )
                val continuousTwilight =
                    civilDawnEvent is SunEvent.AlwaysAbove || civilDuskEvent is SunEvent.AlwaysAbove
                buildNormalDaylightStatus(
                    latitude = latitude,
                    longitude = longitude,
                    localDate = localDate,
                    zoneId = zoneId,
                    timestampMillis = timestampMillis,
                    sunriseMillis = sunriseMillis,
                    sunsetMillis = sunsetMillis,
                    civilDawnMillis = civilDawnMillis,
                    civilDuskMillis = civilDuskMillis,
                    continuousTwilight = continuousTwilight,
                    tripStartedAtMillis = tripStartedAtMillis,
                )
            }
        }
    }

    private fun polarDayStatus(): DaylightStatus = DaylightStatus(
        sunriseMillis = null,
        sunsetMillis = null,
        civilDawnMillis = null,
        civilDuskMillis = null,
        nextSunriseMillis = null,
        nextCivilDawnMillis = null,
        polarState = PolarSolarState.POLAR_DAY,
        phase = DaylightPhase.POLAR_DAY,
        isDaylight = true,
        countdownMillis = null,
        remainingCivilTwilightMillis = null,
        isLowLight = false,
        showLightsShortcut = false,
        turnBackHint = null,
    )

    private fun polarNightStatus(
        civilDawnMillis: Long?,
        civilDuskMillis: Long?,
    ): DaylightStatus = DaylightStatus(
        sunriseMillis = null,
        sunsetMillis = null,
        civilDawnMillis = civilDawnMillis,
        civilDuskMillis = civilDuskMillis,
        nextSunriseMillis = null,
        nextCivilDawnMillis = null,
        polarState = PolarSolarState.POLAR_NIGHT,
        phase = DaylightPhase.POLAR_NIGHT,
        isDaylight = false,
        countdownMillis = null,
        remainingCivilTwilightMillis = null,
        isLowLight = false,
        showLightsShortcut = true,
        turnBackHint = null,
    )

    @Suppress("LongParameterList")
    private fun buildNormalDaylightStatus(
        latitude: Double,
        longitude: Double,
        localDate: LocalDate,
        zoneId: ZoneId,
        timestampMillis: Long,
        sunriseMillis: Long,
        sunsetMillis: Long,
        civilDawnMillis: Long?,
        civilDuskMillis: Long?,
        continuousTwilight: Boolean,
        tripStartedAtMillis: Long?,
    ): DaylightStatus {
        val timing = resolveNormalPhaseTiming(
            latitude = latitude,
            longitude = longitude,
            localDate = localDate,
            zoneId = zoneId,
            timestampMillis = timestampMillis,
            sunriseMillis = sunriseMillis,
            sunsetMillis = sunsetMillis,
            civilDawnMillis = civilDawnMillis,
            civilDuskMillis = civilDuskMillis,
            continuousTwilight = continuousTwilight,
        )
        val isDaylight = timing.phase == DaylightPhase.DAYLIGHT
        val isLowLight = (isDaylight && (timing.countdownMillis ?: Long.MAX_VALUE) <= LOW_LIGHT_THRESHOLD_MS) ||
            timing.phase == DaylightPhase.CIVIL_TWILIGHT_DUSK
        val showLightsShortcut = !isDaylight ||
            (timing.countdownMillis ?: Long.MAX_VALUE) < LIGHTS_SHORTCUT_THRESHOLD_MS

        val turnBackHint = computeTurnBackHint(
            localDate = localDate,
            zoneId = zoneId,
            timestampMillis = timestampMillis,
            sunsetMillis = sunsetMillis,
            phase = timing.phase,
            tripStartedAtMillis = tripStartedAtMillis,
        )

        return DaylightStatus(
            sunriseMillis = sunriseMillis,
            sunsetMillis = sunsetMillis,
            civilDawnMillis = civilDawnMillis,
            civilDuskMillis = civilDuskMillis,
            nextSunriseMillis = timing.nextSunriseMillis,
            nextCivilDawnMillis = timing.nextCivilDawnMillis,
            polarState = PolarSolarState.NORMAL,
            phase = timing.phase,
            isDaylight = isDaylight,
            countdownMillis = timing.countdownMillis,
            remainingCivilTwilightMillis = timing.remainingCivilTwilightMillis,
            isLowLight = isLowLight,
            showLightsShortcut = showLightsShortcut,
            turnBackHint = turnBackHint,
        )
    }

    @Suppress("LongParameterList")
    private fun resolveNormalPhaseTiming(
        latitude: Double,
        longitude: Double,
        localDate: LocalDate,
        zoneId: ZoneId,
        timestampMillis: Long,
        sunriseMillis: Long,
        sunsetMillis: Long,
        civilDawnMillis: Long?,
        civilDuskMillis: Long?,
        continuousTwilight: Boolean,
    ): PhaseTiming = when {
        timestampMillis in sunriseMillis until sunsetMillis -> PhaseTiming(
            phase = DaylightPhase.DAYLIGHT,
            nextSunriseMillis = null,
            nextCivilDawnMillis = null,
            countdownMillis = (sunsetMillis - timestampMillis).coerceAtLeast(0L),
            remainingCivilTwilightMillis = null,
        )
        timestampMillis >= sunsetMillis -> {
            val tomorrow = localDate.plusDays(1)
            val nextSunrise = eventEpochMillis(
                computeSunEvent(latitude, longitude, tomorrow.dayOfYear, OFFICIAL_ZENITH, isSunrise = true),
                tomorrow,
                zoneId,
            )
            val nextCivilDawn = eventEpochMillis(
                computeSunEvent(latitude, longitude, tomorrow.dayOfYear, CIVIL_TWILIGHT_ZENITH, isSunrise = true),
                tomorrow,
                zoneId,
            )
            val isDusk = continuousTwilight || (civilDuskMillis != null && timestampMillis < civilDuskMillis)
            val remainingTwilight = if (!continuousTwilight && isDusk && civilDuskMillis != null) {
                (civilDuskMillis - timestampMillis).coerceAtLeast(0L)
            } else {
                null
            }
            PhaseTiming(
                phase = if (isDusk) DaylightPhase.CIVIL_TWILIGHT_DUSK else DaylightPhase.NIGHT,
                nextSunriseMillis = nextSunrise,
                nextCivilDawnMillis = nextCivilDawn,
                countdownMillis = nextSunrise?.let { (it - timestampMillis).coerceAtLeast(0L) },
                remainingCivilTwilightMillis = remainingTwilight,
            )
        }
        else -> {
            val isDawn = continuousTwilight || (civilDawnMillis != null && timestampMillis >= civilDawnMillis)
            PhaseTiming(
                phase = if (isDawn) DaylightPhase.CIVIL_TWILIGHT_DAWN else DaylightPhase.NIGHT,
                nextSunriseMillis = sunriseMillis,
                nextCivilDawnMillis = civilDawnMillis?.takeIf { timestampMillis < it },
                countdownMillis = (sunriseMillis - timestampMillis).coerceAtLeast(0L),
                remainingCivilTwilightMillis = null,
            )
        }
    }

    private fun computeTurnBackHint(
        localDate: LocalDate,
        zoneId: ZoneId,
        timestampMillis: Long,
        sunsetMillis: Long,
        phase: DaylightPhase,
        tripStartedAtMillis: Long?,
    ): TurnBackHint? {
        val validPhase = phase == DaylightPhase.DAYLIGHT || phase == DaylightPhase.CIVIL_TWILIGHT_DUSK
        val startOfDayMillis = localDate.atStartOfDay(zoneId).toInstant().toEpochMilli()
        val eligible = validPhase &&
            tripStartedAtMillis != null &&
            tripStartedAtMillis in startOfDayMillis until sunsetMillis &&
            tripStartedAtMillis <= timestampMillis
        return if (!eligible || tripStartedAtMillis == null) {
            null
        } else {
            val turnBackMillis = tripStartedAtMillis + (sunsetMillis - tripStartedAtMillis) / 2L
            if (phase == DaylightPhase.DAYLIGHT && timestampMillis <= turnBackMillis) {
                TurnBackHint.TurnBackBy(turnBackMillis)
            } else {
                TurnBackHint.PastTurnBack(turnBackMillis)
            }
        }
    }

    private fun resolveWrappedCivilDawn(
        latitude: Double,
        longitude: Double,
        localDate: LocalDate,
        zoneId: ZoneId,
        sunriseMillis: Long,
        rawCivilDawn: Long?,
    ): Long? {
        if (rawCivilDawn == null || rawCivilDawn <= sunriseMillis) return rawCivilDawn
        val prevDay = localDate.minusDays(1)
        val prevEvent = computeSunEvent(latitude, longitude, prevDay.dayOfYear, CIVIL_TWILIGHT_ZENITH, isSunrise = true)
        return eventEpochMillis(prevEvent, prevDay, zoneId)?.takeIf { it <= sunriseMillis }
    }

    private fun resolveWrappedCivilDusk(
        latitude: Double,
        longitude: Double,
        localDate: LocalDate,
        zoneId: ZoneId,
        sunsetMillis: Long,
        rawCivilDusk: Long?,
    ): Long? {
        if (rawCivilDusk == null || rawCivilDusk >= sunsetMillis) return rawCivilDusk
        val nextDay = localDate.plusDays(1)
        val nextEvent = computeSunEvent(
            latitude,
            longitude,
            nextDay.dayOfYear,
            CIVIL_TWILIGHT_ZENITH,
            isSunrise = false,
        )
        return eventEpochMillis(nextEvent, nextDay, zoneId)?.takeIf { it >= sunsetMillis }
    }

    private fun eventEpochMillis(event: SunEvent, localDate: LocalDate, zoneId: ZoneId): Long? =
        (event as? SunEvent.Time)?.let { toLocalDayEpochMillis(localDate, it.utcHour, zoneId) }

    private fun computeSunEvent(
        latitude: Double,
        longitude: Double,
        dayOfYear: Int,
        zenithDeg: Double,
        isSunrise: Boolean,
    ): SunEvent {
        val clampedLat = latitude.coerceIn(-MAX_LATITUDE, MAX_LATITUDE)
        val lngHour = longitude / 15.0
        val t = if (isSunrise) {
            dayOfYear + ((6.0 - lngHour) / 24.0)
        } else {
            dayOfYear + ((18.0 - lngHour) / 24.0)
        }

        val meanAnomalyDeg = (0.9856 * t) - 3.289
        val meanAnomalyRad = Math.toRadians(meanAnomalyDeg)

        var trueLongitudeDeg = meanAnomalyDeg +
            (1.916 * sin(meanAnomalyRad)) +
            (0.020 * sin(2.0 * meanAnomalyRad)) +
            282.634
        trueLongitudeDeg = normalizeDegrees(trueLongitudeDeg)
        val trueLongitudeRad = Math.toRadians(trueLongitudeDeg)

        var rightAscensionDeg = Math.toDegrees(atan(0.91764 * tan(trueLongitudeRad)))
        rightAscensionDeg = normalizeDegrees(rightAscensionDeg)

        val lQuadrant = floor(trueLongitudeDeg / 90.0) * 90.0
        val raQuadrant = floor(rightAscensionDeg / 90.0) * 90.0
        rightAscensionDeg += (lQuadrant - raQuadrant)
        val rightAscensionHours = rightAscensionDeg / 15.0

        val sinDec = 0.39782 * sin(trueLongitudeRad)
        val cosDec = cos(asin(sinDec))

        val latRad = Math.toRadians(clampedLat)
        val zenithRad = Math.toRadians(zenithDeg)
        val cosH = (cos(zenithRad) - (sinDec * sin(latRad))) / (cosDec * cos(latRad))

        return when {
            cosH < -1.0 -> SunEvent.AlwaysAbove
            cosH > 1.0 -> SunEvent.AlwaysBelow
            else -> {
                val hDeg = if (isSunrise) {
                    360.0 - Math.toDegrees(acos(cosH))
                } else {
                    Math.toDegrees(acos(cosH))
                }
                val hHours = hDeg / 15.0
                val localMeanTime = hHours + rightAscensionHours - (0.06571 * t) - 6.622
                val utHours = localMeanTime - lngHour
                SunEvent.Time(normalizeHours(utHours))
            }
        }
    }

    private fun normalizeDegrees(value: Double): Double {
        var norm = value % 360.0
        if (norm < 0) norm += 360.0
        return norm
    }

    private fun normalizeHours(value: Double): Double {
        var norm = value % 24.0
        if (norm < 0) norm += 24.0
        return norm
    }

    /**
     * Ported from WearSolarCalculator: maps the UTC clock hour onto the matching local calendar day
     * wherever sunrise or sunset crosses UTC midnight (e.g. Sydney, Los Angeles).
     */
    private fun toLocalDayEpochMillis(localDate: LocalDate, utcHour: Double, zoneId: ZoneId): Long {
        val candidates = listOf(localDate.minusDays(1), localDate, localDate.plusDays(1))
            .map { utcDate -> toEpochMillis(utcDate, utcHour) }
        return candidates.firstOrNull { millis ->
            Instant.ofEpochMilli(millis).atZone(zoneId).toLocalDate() == localDate
        } ?: toEpochMillis(localDate, utcHour)
    }

    private fun toEpochMillis(utcDate: LocalDate, utcHour: Double): Long {
        val hours = utcHour.toInt()
        val minutesFraction = (utcHour - hours) * 60.0
        val minutes = minutesFraction.toInt()
        val seconds = ((minutesFraction - minutes) * 60.0).toInt()

        val utcDateTime = ZonedDateTime.of(
            utcDate.year,
            utcDate.monthValue,
            utcDate.dayOfMonth,
            hours.coerceIn(0, 23),
            minutes.coerceIn(0, 59),
            seconds.coerceIn(0, 59),
            0,
            ZoneId.of("UTC"),
        )
        return utcDateTime.toInstant().toEpochMilli()
    }
}
