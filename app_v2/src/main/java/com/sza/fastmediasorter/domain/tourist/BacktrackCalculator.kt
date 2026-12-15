package com.sza.fastmediasorter.domain.tourist

import com.sza.fastmediasorter.domain.model.tourist.BacktrackReading
import com.sza.fastmediasorter.domain.model.tourist.HeadingSource
import com.sza.fastmediasorter.domain.model.tourist.SavedSpot
import com.sza.fastmediasorter.domain.model.tourist.SpotAltitudeReference
import com.sza.fastmediasorter.domain.model.tourist.SpotAltitudeSource
import com.sza.fastmediasorter.domain.model.tourist.SpotOrigin
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** FMSAND-5665: where the user stands now, in the same terms a [SavedSpot] is stored in. */
data class BacktrackPosition(
    val latitude: Double,
    val longitude: Double,
    val altitudeMeters: Double?,
    val altitudeSource: SpotAltitudeSource?,
    val altitudeReference: SpotAltitudeReference?,
    val origin: SpotOrigin,
)

/**
 * FMSAND-5665: the heading candidates. [compassTrueDegrees] is already corrected to true north;
 * [courseDegrees] is the direction of travel, present only while moving.
 */
data class HeadingInput(
    val compassTrueDegrees: Float?,
    val compassReliable: Boolean,
    val magneticInterference: Boolean,
    val courseDegrees: Float?,
)

/**
 * FMSAND-5665: distance, bearing, return arrow and elevation difference to a saved spot.
 *
 * The heading order is compass, then course over ground, then none: near metal or uncalibrated the
 * compass would point confidently the wrong way, and while walking the course is the honest fallback.
 */
object BacktrackCalculator {

    private const val EARTH_RADIUS_M = 6_371_008.8
    private const val FULL_CIRCLE = 360.0

    fun compute(from: BacktrackPosition, target: SavedSpot, heading: HeadingInput): BacktrackReading {
        val bearing = initialBearing(from.latitude, from.longitude, target.latitude, target.longitude)
        val compass = heading.compassTrueDegrees
        val compassUsable = compass != null && heading.compassReliable && !heading.magneticInterference
        val (source, headingDegrees) = when {
            compassUsable -> HeadingSource.COMPASS to compass
            heading.courseDegrees != null -> HeadingSource.COURSE to heading.courseDegrees
            else -> HeadingSource.NONE to null
        }
        return BacktrackReading(
            distanceMeters = haversineMeters(from.latitude, from.longitude, target.latitude, target.longitude),
            bearingTrueDegrees = bearing.toFloat(),
            arrowDegrees = headingDegrees?.let { normalise(bearing - it).toFloat() },
            headingSource = source,
            elevationDeltaMeters = elevationDelta(from, target),
            calibrationAdvised = compass != null && !compassUsable,
        )
    }

    fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val phi1 = Math.toRadians(lat1)
        val phi2 = Math.toRadians(lat2)
        val dPhi = Math.toRadians(lat2 - lat1)
        val dLambda = Math.toRadians(lon2 - lon1)
        val a = sin(dPhi / 2) * sin(dPhi / 2) + cos(phi1) * cos(phi2) * sin(dLambda / 2) * sin(dLambda / 2)
        return 2 * EARTH_RADIUS_M * asin(min(1.0, sqrt(a)))
    }

    fun initialBearing(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val phi1 = Math.toRadians(lat1)
        val phi2 = Math.toRadians(lat2)
        val dLambda = Math.toRadians(lon2 - lon1)
        val y = sin(dLambda) * cos(phi2)
        val x = cos(phi1) * sin(phi2) - sin(phi1) * cos(phi2) * cos(dLambda)
        return normalise(Math.toDegrees(atan2(y, x)))
    }

    private fun elevationDelta(from: BacktrackPosition, target: SavedSpot): Double? {
        val here = from.altitudeMeters
        val there = target.altitudeMeters
        val comparable = here != null && there != null &&
            from.altitudeSource != null && from.altitudeSource == target.altitudeSource &&
            from.altitudeReference != null && from.altitudeReference == target.altitudeReference &&
            (from.altitudeSource != SpotAltitudeSource.BAROMETRIC || from.origin == target.origin)
        return if (comparable && here != null && there != null) there - here else null
    }

    private fun normalise(degrees: Double): Double = ((degrees % FULL_CIRCLE) + FULL_CIRCLE) % FULL_CIRCLE
}
