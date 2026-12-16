package com.sza.fastmediasorter.wear.domain.usecase

import com.sza.fastmediasorter.wear.domain.repository.WearTouristSavedSpotsRepository
import com.sza.fastmediasorter.wear.domain.tourist.WearBacktrackCalculator
import com.sza.fastmediasorter.wear.domain.tourist.WearBacktrackPosition
import com.sza.fastmediasorter.wear.domain.tourist.WearBacktrackReading
import com.sza.fastmediasorter.wear.domain.tourist.WearCircularHeadingFilter
import com.sza.fastmediasorter.wear.domain.tourist.WearHeadingInput
import com.sza.fastmediasorter.wear.domain.tourist.WearSavedSpot
import com.sza.fastmediasorter.wear.domain.tourist.WearSavedSpotsSnapshot
import com.sza.fastmediasorter.wear.domain.tourist.WearSpotAltitudeReference
import com.sza.fastmediasorter.wear.domain.tourist.WearSpotAltitudeSource
import com.sza.fastmediasorter.wear.domain.tourist.WearSpotOrigin
import com.sza.fastmediasorter.wear.domain.tourist.WearTouristState
import com.sza.fastmediasorter.wear.domain.tourist.WearWaypointStats
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import javax.inject.Inject
import kotlin.math.roundToInt

/**
 * FMSAND-5665: folds the active saved spot and the way back to it into the watch Tourist state; mirror
 * of the phone's ObserveTouristWaypointUseCase. Rounded before `distinctUntilChanged`, so the waypoint
 * adds no recomposition beyond the telemetry's own cadence.
 */
class ObserveWearTouristWaypointUseCase @Inject constructor(
    private val repository: WearTouristSavedSpotsRepository,
) {

    operator fun invoke(telemetry: Flow<WearTouristState>): Flow<WearTouristState> = flow {
        repository.ensureLoaded()
        val filter = WearCircularHeadingFilter()
        val merged = telemetry
            .combine(repository.snapshot) { state, spots -> state.copy(waypoint = waypoint(state, spots, filter)) }
            .distinctUntilChanged()
        emitAll(merged)
    }

    private fun waypoint(
        state: WearTouristState,
        spots: WearSavedSpotsSnapshot,
        filter: WearCircularHeadingFilter,
    ): WearWaypointStats {
        val active = spots.active
        val latitude = state.latitude
        val longitude = state.longitude
        val reading = if (active != null && latitude != null && longitude != null) {
            val from = position(state, latitude, longitude, active)
            rounded(WearBacktrackCalculator.compute(from, active, heading(state, filter)))
        } else {
            null
        }
        return WearWaypointStats(active = active, reading = reading, liveCount = spots.live.size, isFull = spots.isFull)
    }

    private fun position(
        state: WearTouristState,
        latitude: Double,
        longitude: Double,
        target: WearSavedSpot,
    ): WearBacktrackPosition {
        val baro = state.baroAltitudeMeters
        val gps = state.altitudeMeters
        return when {
            target.altitudeSource == WearSpotAltitudeSource.BAROMETRIC && baro != null -> WearBacktrackPosition(
                latitude,
                longitude,
                baro,
                WearSpotAltitudeSource.BAROMETRIC,
                WearSpotAltitudeReference.PRESSURE,
                WearSpotOrigin.WATCH,
            )
            gps != null -> WearBacktrackPosition(
                latitude,
                longitude,
                gps,
                WearSpotAltitudeSource.GPS,
                gpsReference(state),
                WearSpotOrigin.WATCH,
            )
            else -> WearBacktrackPosition(latitude, longitude, null, null, null, WearSpotOrigin.WATCH)
        }
    }

    private fun gpsReference(state: WearTouristState): WearSpotAltitudeReference =
        if (state.gpsAltitudeIsEllipsoid) WearSpotAltitudeReference.ELLIPSOID else WearSpotAltitudeReference.MSL

    private fun heading(state: WearTouristState, filter: WearCircularHeadingFilter): WearHeadingInput {
        val magnetic = state.azimuthDegrees
        val trueHeading = magnetic?.let { azimuth ->
            val corrected = azimuth + (state.declinationDegrees ?: 0f)
            filter.update((corrected % FULL_CIRCLE + FULL_CIRCLE) % FULL_CIRCLE)
        }
        return WearHeadingInput(
            compassTrueDegrees = trueHeading,
            compassReliable = state.hasCompassSensor && state.compassAccuracy > 0,
            magneticInterference = state.magneticInterference,
            courseDegrees = state.courseDegrees,
        )
    }

    private fun rounded(reading: WearBacktrackReading): WearBacktrackReading = reading.copy(
        distanceMeters = reading.distanceMeters.roundToInt().toDouble(),
        bearingTrueDegrees = reading.bearingTrueDegrees.roundToInt().toFloat(),
        arrowDegrees = reading.arrowDegrees?.let { (it.roundToInt() % FULL_CIRCLE_INT).toFloat() },
        elevationDeltaMeters = reading.elevationDeltaMeters?.roundToInt()?.toDouble(),
    )

    private companion object {
        const val FULL_CIRCLE = 360f
        const val FULL_CIRCLE_INT = 360
    }
}
