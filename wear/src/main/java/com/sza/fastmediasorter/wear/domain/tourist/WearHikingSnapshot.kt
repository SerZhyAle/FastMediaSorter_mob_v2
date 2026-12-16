package com.sza.fastmediasorter.wear.domain.tourist

/**
 * FMSAND-5669: the last position the open Tourist screen recorded, with the pressure read at that moment.
 *
 * [elevationMeters] is height above sea level or null - never a height over the WGS84 ellipsoid, which
 * would anchor the barometric altitude tens of metres off.
 */
data class WearHikingFix(
    val latitude: Double,
    val longitude: Double,
    val elevationMeters: Double?,
    val pressureHpa: Float?,
    val atMillis: Long,
) {
    companion object
}

/**
 * The live Tourist state as a fix, or null without a position. A sea-level GPS height wins, then a calibrated
 * barometric one; an ellipsoid height or an uncalibrated barometric guess leaves the elevation unknown.
 */
fun WearHikingFix.Companion.from(state: WearTouristState, atMillis: Long): WearHikingFix? {
    val latitude = state.latitude
    val longitude = state.longitude
    if (latitude == null || longitude == null) return null
    val elevation = when {
        state.altitudeMeters != null && !state.gpsAltitudeIsEllipsoid -> state.altitudeMeters
        !state.baroAltitudeApproximate -> state.baroAltitudeMeters
        else -> null
    }
    return WearHikingFix(
        latitude = latitude,
        longitude = longitude,
        elevationMeters = elevation,
        pressureHpa = state.pressureHpa,
        atMillis = atMillis,
    )
}

/**
 * FMSAND-5669: what the hiking readings outside the Tourist screen are computed from - the last fix and a
 * passive pressure history that feeds the trend while the screen is closed.
 */
data class WearHikingSnapshot(
    val fix: WearHikingFix?,
    val pressureSamples: List<WearPressureSample>,
) {
    companion object {
        val EMPTY = WearHikingSnapshot(fix = null, pressureSamples = emptyList())
    }
}
