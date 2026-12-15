package com.sza.fastmediasorter.domain.usecase.tourist

import com.sza.fastmediasorter.domain.model.sensors.SensorAccuracy
import com.sza.fastmediasorter.domain.model.tourist.BacktrackReading
import com.sza.fastmediasorter.domain.model.tourist.SavedSpot
import com.sza.fastmediasorter.domain.model.tourist.SavedSpotsSnapshot
import com.sza.fastmediasorter.domain.model.tourist.SpotAltitudeReference
import com.sza.fastmediasorter.domain.model.tourist.SpotAltitudeSource
import com.sza.fastmediasorter.domain.model.tourist.SpotOrigin
import com.sza.fastmediasorter.domain.model.tourist.TouristDashboardState
import com.sza.fastmediasorter.domain.model.tourist.WaypointStats
import com.sza.fastmediasorter.domain.repository.TouristSavedSpotsRepository
import com.sza.fastmediasorter.domain.tourist.BacktrackCalculator
import com.sza.fastmediasorter.domain.tourist.BacktrackPosition
import com.sza.fastmediasorter.domain.tourist.CircularHeadingFilter
import com.sza.fastmediasorter.domain.tourist.HeadingInput
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import javax.inject.Inject
import kotlin.math.roundToInt

/**
 * FMSAND-5665: folds the active saved spot and the way back to it into the dashboard state.
 *
 * The reading rides the dashboard's own cadence and is rounded (one metre, one degree) before the
 * `distinctUntilChanged`, so the waypoint never makes the screen rebind more often than it already does.
 * The heading filter belongs to one collection, so two screens never share a smoothing history.
 */
class ObserveTouristWaypointUseCase @Inject constructor(
    private val repository: TouristSavedSpotsRepository,
) {

    operator fun invoke(dashboard: Flow<TouristDashboardState>): Flow<TouristDashboardState> = flow {
        repository.ensureLoaded()
        val filter = CircularHeadingFilter()
        val merged = dashboard
            .combine(repository.snapshot) { state, spots -> state.copy(waypoint = waypoint(state, spots, filter)) }
            .distinctUntilChanged()
        emitAll(merged)
    }

    private fun waypoint(
        state: TouristDashboardState,
        spots: SavedSpotsSnapshot,
        filter: CircularHeadingFilter,
    ): WaypointStats {
        val active = spots.active
        val latitude = state.latitude
        val longitude = state.longitude
        val positionKnown = latitude != null && longitude != null
        val reading = if (active != null && latitude != null && longitude != null) {
            val from = position(state, latitude, longitude, active)
            rounded(BacktrackCalculator.compute(from, active, heading(state, filter)))
        } else {
            null
        }
        return WaypointStats(
            active = active,
            reading = reading,
            liveCount = spots.live.size,
            isFull = spots.isFull,
            positionKnown = positionKnown,
        )
    }

    /** The current altitude is taken from the same sensor the spot used, so the difference can exist. */
    private fun position(
        state: TouristDashboardState,
        latitude: Double,
        longitude: Double,
        target: SavedSpot,
    ): BacktrackPosition {
        val baro = state.pressure.baroAltitudeMeters
        val gps = state.altitudeMeters
        val gpsEllipsoid = state.gpsAltitudeIsEllipsoid
        return when {
            target.altitudeSource == SpotAltitudeSource.BAROMETRIC && baro != null -> BacktrackPosition(
                latitude,
                longitude,
                baro,
                SpotAltitudeSource.BAROMETRIC,
                SpotAltitudeReference.PRESSURE,
                SpotOrigin.PHONE,
            )
            gps != null && gpsEllipsoid != null -> BacktrackPosition(
                latitude,
                longitude,
                gps,
                SpotAltitudeSource.GPS,
                if (gpsEllipsoid) SpotAltitudeReference.ELLIPSOID else SpotAltitudeReference.MSL,
                SpotOrigin.PHONE,
            )
            else -> BacktrackPosition(latitude, longitude, null, null, null, SpotOrigin.PHONE)
        }
    }

    private fun heading(state: TouristDashboardState, filter: CircularHeadingFilter): HeadingInput {
        val raw = state.navigation.trueAzimuthDegrees ?: state.azimuthDegrees
        return HeadingInput(
            compassTrueDegrees = raw?.let { filter.update(it) },
            compassReliable = state.compassAccuracy != SensorAccuracy.UNRELIABLE,
            magneticInterference = state.environment.magneticInterference,
            courseDegrees = state.navigation.courseDegrees,
        )
    }

    private fun rounded(reading: BacktrackReading): BacktrackReading = reading.copy(
        distanceMeters = reading.distanceMeters.roundToInt().toDouble(),
        bearingTrueDegrees = reading.bearingTrueDegrees.roundToInt().toFloat(),
        arrowDegrees = reading.arrowDegrees?.let { (it.roundToInt() % FULL_CIRCLE).toFloat() },
        elevationDeltaMeters = reading.elevationDeltaMeters?.roundToInt()?.toDouble(),
    )

    private companion object {
        const val FULL_CIRCLE = 360
    }
}
