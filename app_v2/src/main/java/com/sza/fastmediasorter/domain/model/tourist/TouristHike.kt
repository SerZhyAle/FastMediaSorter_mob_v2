package com.sza.fastmediasorter.domain.model.tourist

/**
 * FMSAND-5666: one finished walk of the Hike Log.
 *
 * Values are raw SI units (metres, milliseconds, km/h): averages, pace and unit text are derived at render
 * time, so a switch between metric and imperial re-renders old hikes without rewriting them. No
 * coordinates are kept. [steps] is null when the trip did not count its own steps, and the summary then
 * omits the row instead of showing zero.
 */
data class TouristHike(
    val id: String,
    val source: TouristHikeSource,
    val title: String,
    val startedAtMillis: Long,
    val endedAtMillis: Long,
    val distanceMeters: Double,
    val gainMeters: Double,
    val lossMeters: Double,
    val movingMillis: Long,
    val maxSpeedKmh: Float,
    val elevationSource: ElevationSource?,
    val steps: Long?,
) {
    val elapsedMillis: Long get() = (endedAtMillis - startedAtMillis).coerceAtLeast(0L)
}

enum class TouristHikeSource {
    PHONE,
    WATCH,
}
