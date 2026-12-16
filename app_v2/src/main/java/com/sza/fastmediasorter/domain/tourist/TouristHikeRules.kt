package com.sza.fastmediasorter.domain.tourist

import com.sza.fastmediasorter.domain.model.tourist.TouristHike
import com.sza.fastmediasorter.domain.model.tourist.TouristHikeSource
import com.sza.fastmediasorter.domain.model.tourist.TouristTripSnapshot

/**
 * FMSAND-5666: the platform-free rules of a saved hike, shared in wording with the watch and the Tourist
 * port: when a trip counts as empty, how a hike is identified and how a trip becomes a hike.
 */
object TouristHikeRules {

    /** Empty means nothing was recorded at all; any distance, climb or elapsed time is worth asking about. */
    fun isEmpty(trip: TouristTripSnapshot): Boolean =
        trip.startedAtMillis == null &&
            trip.distanceMeters <= 0.0 &&
            trip.gainMeters <= 0.0 &&
            trip.lossMeters <= 0.0

    /**
     * Derived from the source and the start mark, so saving the same trip twice - a process stopped between
     * the write and the reset, or a watch hike delivered again - lands on one record.
     */
    fun hikeId(source: TouristHikeSource, startedAtMillis: Long): String = "${source.name}-$startedAtMillis"

    /** The end of a hike is the moment of saving, matching the dashboard's "now minus start" elapsed time. */
    fun fromTrip(trip: TouristTripSnapshot, source: TouristHikeSource, title: String, nowMillis: Long): TouristHike {
        val start = trip.startedAtMillis ?: nowMillis
        return TouristHike(
            id = hikeId(source, start),
            source = source,
            title = title.trim(),
            startedAtMillis = start,
            endedAtMillis = maxOf(start, nowMillis),
            distanceMeters = trip.distanceMeters,
            gainMeters = trip.gainMeters,
            lossMeters = trip.lossMeters,
            movingMillis = trip.movingMillis,
            maxSpeedKmh = trip.maxSpeedKmh,
            elevationSource = trip.elevationSource,
            steps = trip.steps,
        )
    }
}
