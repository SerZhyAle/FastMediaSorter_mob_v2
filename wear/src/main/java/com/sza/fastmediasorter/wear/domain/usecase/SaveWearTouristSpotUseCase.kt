package com.sza.fastmediasorter.wear.domain.usecase

import com.sza.fastmediasorter.wear.domain.repository.WearTouristSavedSpotsRepository
import com.sza.fastmediasorter.wear.domain.repository.WearTouristSpotSyncPublisher
import com.sza.fastmediasorter.wear.domain.tourist.WearSavedSpot
import com.sza.fastmediasorter.wear.domain.tourist.WearSavedSpotsSnapshot
import com.sza.fastmediasorter.wear.domain.tourist.WearSpotAltitudeReference
import com.sza.fastmediasorter.wear.domain.tourist.WearSpotAltitudeSource
import com.sza.fastmediasorter.wear.domain.tourist.WearSpotOrigin
import com.sza.fastmediasorter.wear.domain.tourist.WearTouristState
import com.sza.fastmediasorter.wear.domain.tourist.WearTripMotionPolicy
import java.util.UUID
import javax.inject.Inject

/** FMSAND-5665: mirror of the phone's SaveSpotResult; the watch shows each as its own short message. */
sealed interface WearSaveSpotResult {

    data class Saved(val spot: WearSavedSpot) : WearSaveSpotResult

    data object NoFix : WearSaveSpotResult

    data object ApproximateOnly : WearSaveSpotResult

    data object Full : WearSaveSpotResult
}

/**
 * FMSAND-5665: saves the watch's position as a spot in one tap and makes it the arrow's target.
 *
 * Same rules as the phone: only a precise, trusted fix, never a fifty-first live spot. The label comes
 * from the UI (the current time), because the watch asks for no typing.
 */
class SaveWearTouristSpotUseCase @Inject constructor(
    private val repository: WearTouristSavedSpotsRepository,
    private val publisher: WearTouristSpotSyncPublisher,
) {

    suspend operator fun invoke(state: WearTouristState, label: String, nowMillis: Long): WearSaveSpotResult {
        repository.ensureLoaded()
        val latitude = state.latitude
        val longitude = state.longitude
        val accuracy = state.gpsAccuracyMeters
        val trusted = accuracy != null && accuracy <= WearTripMotionPolicy.TRUSTED_HORIZONTAL_ACCURACY_M
        val result = when {
            !state.hasLocationPermission || state.isApproximateLocationOnly -> WearSaveSpotResult.ApproximateOnly
            latitude == null || longitude == null || !trusted -> WearSaveSpotResult.NoFix
            repository.snapshot.value.isFull -> WearSaveSpotResult.Full
            else -> WearSaveSpotResult.Saved(buildSpot(state, latitude, longitude, label, nowMillis))
        }
        if (result is WearSaveSpotResult.Saved) {
            repository.upsert(result.spot)
            repository.setActive(result.spot.id)
            publisher.publish(repository.snapshot.value)
        }
        return result
    }

    private fun buildSpot(
        state: WearTouristState,
        latitude: Double,
        longitude: Double,
        label: String,
        nowMillis: Long,
    ): WearSavedSpot {
        val gps = state.altitudeMeters
        val baro = state.baroAltitudeMeters
        val altitude = when {
            gps != null -> Triple(
                gps,
                WearSpotAltitudeSource.GPS,
                gpsReference(state),
            )
            baro != null -> Triple(baro, WearSpotAltitudeSource.BAROMETRIC, WearSpotAltitudeReference.PRESSURE)
            else -> null
        }
        return WearSavedSpot(
            id = UUID.randomUUID().toString(),
            label = label.trim().take(WearSavedSpotsSnapshot.MAX_LABEL_LENGTH),
            latitude = latitude,
            longitude = longitude,
            accuracyMeters = state.gpsAccuracyMeters,
            altitudeMeters = altitude?.first,
            altitudeSource = altitude?.second,
            altitudeReference = altitude?.third,
            origin = WearSpotOrigin.WATCH,
            savedAtMillis = nowMillis,
            modifiedAtMillis = nowMillis,
        )
    }

    private fun gpsReference(state: WearTouristState): WearSpotAltitudeReference =
        if (state.gpsAltitudeIsEllipsoid) WearSpotAltitudeReference.ELLIPSOID else WearSpotAltitudeReference.MSL
}
