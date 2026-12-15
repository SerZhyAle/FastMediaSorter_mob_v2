package com.sza.fastmediasorter.wear.domain.tourist

import com.sza.fastmediasorter.wear.domain.model.WearTouristHikePayload

/**
 * FMSAND-5666: one finished walk saved on the watch, mirrored to the phone until acknowledged.
 */
data class WearTouristHike(
    val id: String,
    val title: String,
    val startedAtMillis: Long,
    val endedAtMillis: Long,
    val distanceMeters: Double,
    val gainMeters: Double,
    val lossMeters: Double,
    val movingMillis: Long,
    val maxSpeedKmh: Float,
    val elevationSource: WearElevationSource?,
    val delivered: Boolean = false,
) {
    fun toPayload(): WearTouristHikePayload = WearTouristHikePayload(
        id = id,
        title = title,
        startedAtMillis = startedAtMillis,
        endedAtMillis = endedAtMillis,
        distanceMeters = distanceMeters,
        gainMeters = gainMeters,
        lossMeters = lossMeters,
        movingMillis = movingMillis,
        maxSpeedKmh = maxSpeedKmh,
        elevationSource = elevationSource?.name,
        steps = null,
    )
}

/**
 * FMSAND-5666: watch side mirror of `TouristHikeRules` - empty-trip test, id and trip conversion.
 */
object WearTouristHikeRules {

    /** Empty means nothing was recorded at all; any distance, climb or elapsed time asks first. */
    fun isEmpty(trip: WearTripSnapshot): Boolean =
        trip.startedAtMillis == null &&
            trip.distanceMeters <= 0.0 &&
            trip.gainMeters <= 0.0 &&
            trip.lossMeters <= 0.0

    /** Matches `TouristHikeSource.WATCH.name + "-" + startedAtMillis` on the phone. */
    fun hikeId(startedAtMillis: Long): String = "$SOURCE_WATCH-$startedAtMillis"

    fun fromTrip(trip: WearTripSnapshot, title: String, nowMillis: Long): WearTouristHike {
        val start = trip.startedAtMillis ?: nowMillis
        return WearTouristHike(
            id = hikeId(start),
            title = title.trim(),
            startedAtMillis = start,
            endedAtMillis = maxOf(start, nowMillis),
            distanceMeters = trip.distanceMeters,
            gainMeters = trip.gainMeters,
            lossMeters = trip.lossMeters,
            movingMillis = trip.movingMillis,
            maxSpeedKmh = trip.maxSpeedKmh,
            elevationSource = trip.elevationSource,
            delivered = false,
        )
    }

    private const val SOURCE_WATCH = "WATCH"
}
