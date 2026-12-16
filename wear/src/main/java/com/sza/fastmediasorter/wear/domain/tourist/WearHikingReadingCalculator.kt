package com.sza.fastmediasorter.wear.domain.tourist

import java.time.ZoneId
import java.util.concurrent.TimeUnit

/**
 * FMSAND-5669: the decisions behind the four hiking readings, kept pure so every empty state is
 * unit-testable. Reads nothing but its arguments.
 */
object WearHikingReadingCalculator {

    private const val FIX_TRUSTED_FOR_HOURS = 3L

    /** Past this age the stored fix may be far from where the wearer is now, so its altitude is marked. */
    private val FIX_TRUSTED_FOR_MS = TimeUnit.HOURS.toMillis(FIX_TRUSTED_FOR_HOURS)

    fun sun(fix: WearHikingFix?, nowMillis: Long, zoneId: ZoneId): WearHikingReadingValue {
        val status = fix?.let {
            WearSolarCalculator.calculateDaylight(
                latitude = it.latitude,
                longitude = it.longitude,
                timestampMillis = nowMillis,
                zoneId = zoneId,
            )
        }
        return when (status?.polarState) {
            null -> WearHikingReadingValue.NoFix
            WearPolarSolarState.POLAR_DAY -> WearHikingReadingValue.SunPolar(isPolarDay = true)
            WearPolarSolarState.POLAR_NIGHT -> WearHikingReadingValue.SunPolar(isPolarDay = false)
            WearPolarSolarState.NORMAL -> nextSunEvent(status, nowMillis)
        }
    }

    fun pressure(
        hasSensor: Boolean,
        latest: WearPressureSample?,
        trend: WearPressureTrendResult,
    ): WearHikingReadingValue = when {
        !hasSensor -> WearHikingReadingValue.Unavailable
        latest == null -> WearHikingReadingValue.NoFix
        else -> WearHikingReadingValue.Pressure(
            hectopascals = latest.hectopascals,
            trend = (trend as? WearPressureTrendResult.Ready)?.trend,
        )
    }

    /**
     * The fix anchors the barometer: its elevation plus the height the pressure change since then stands
     * for. Without an anchor the standard atmosphere is used, and the value is marked approximate.
     */
    fun altitude(fix: WearHikingFix?, pressureNowHpa: Float?, nowMillis: Long): WearHikingReadingValue {
        val fixElevation = fix?.elevationMeters
        val fixPressure = fix?.pressureHpa
        val fixIsOld = fix != null && nowMillis - fix.atMillis > FIX_TRUSTED_FOR_MS
        return when {
            pressureNowHpa != null && fixElevation != null && fixPressure != null -> WearHikingReadingValue.Altitude(
                metres = fixElevation + standardAltitude(pressureNowHpa) - standardAltitude(fixPressure),
                approximate = fixIsOld,
            )
            pressureNowHpa != null -> WearHikingReadingValue.Altitude(
                metres = standardAltitude(pressureNowHpa),
                approximate = true,
            )
            fixElevation != null -> WearHikingReadingValue.Altitude(fixElevation, approximate = fixIsOld)
            else -> WearHikingReadingValue.NoFix
        }
    }

    /** Zero is a real distance here: no trip yet reads "0 km", never an empty slot. */
    fun tripDistance(metres: Double): WearHikingReadingValue =
        WearHikingReadingValue.TripDistance(metres.coerceAtLeast(0.0))

    private fun nextSunEvent(status: WearDaylightStatus, nowMillis: Long): WearHikingReadingValue {
        val next = listOfNotNull(
            status.sunriseMillis?.let { WearHikingReadingValue.SunEvent(it, isSunset = false) },
            status.sunsetMillis?.let { WearHikingReadingValue.SunEvent(it, isSunset = true) },
            status.nextSunriseMillis?.let { WearHikingReadingValue.SunEvent(it, isSunset = false) },
        ).filter { it.atMillis > nowMillis }.minByOrNull { it.atMillis }
        // After today's sunset with no sunrise tomorrow, the polar night is beginning.
        return next ?: WearHikingReadingValue.SunPolar(isPolarDay = false)
    }

    private fun standardAltitude(pressureHpa: Float): Double = WearBarometricAltitudeCalibrator().altitude(
        pressureHpa = pressureHpa,
        seaLevelHpa = null,
        gpsAltitudeM = null,
        gpsVerticalAccuracyM = null,
        gpsAltitudeIsEllipsoid = false,
    ).metres
}
