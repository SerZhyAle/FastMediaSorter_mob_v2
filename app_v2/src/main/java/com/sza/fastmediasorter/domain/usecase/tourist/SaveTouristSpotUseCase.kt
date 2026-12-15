package com.sza.fastmediasorter.domain.usecase.tourist

import com.sza.fastmediasorter.domain.model.tourist.SavedSpot
import com.sza.fastmediasorter.domain.model.tourist.SavedSpotsSnapshot
import com.sza.fastmediasorter.domain.model.tourist.SpotAltitudeReference
import com.sza.fastmediasorter.domain.model.tourist.SpotAltitudeSource
import com.sza.fastmediasorter.domain.model.tourist.SpotOrigin
import com.sza.fastmediasorter.domain.model.tourist.TouristDashboardState
import com.sza.fastmediasorter.domain.model.tourist.TripMotionPolicy
import com.sza.fastmediasorter.domain.repository.TouristSavedSpotsRepository
import com.sza.fastmediasorter.domain.repository.TouristSpotSyncPublisher
import java.util.UUID
import javax.inject.Inject

/** FMSAND-5665: why a save did or did not happen; the screen turns each into its own message. */
sealed interface SaveSpotResult {

    data class Saved(val spot: SavedSpot) : SaveSpotResult

    /** No position yet, or one too coarse to walk back to. */
    data object NoFix : SaveSpotResult

    /** Only approximate location is granted; a spot saved from it could be hundreds of metres off. */
    data object ApproximateOnly : SaveSpotResult

    data object Full : SaveSpotResult
}

/**
 * FMSAND-5665: saves the current position as a spot and makes it the arrow's target.
 *
 * A spot is saved only from a precise, trusted fix: an arrow back to a guessed place is worse than a
 * refusal that says why. The fifty-first live spot is refused rather than evicting an old one the user
 * may still be walking back to.
 */
class SaveTouristSpotUseCase @Inject constructor(
    private val repository: TouristSavedSpotsRepository,
    private val publisher: TouristSpotSyncPublisher,
) {

    suspend operator fun invoke(
        state: TouristDashboardState,
        preciseGranted: Boolean,
        label: String,
        nowMillis: Long,
    ): SaveSpotResult {
        repository.ensureLoaded()
        val latitude = state.latitude
        val longitude = state.longitude
        val accuracy = state.navigation.gpsAccuracyMeters
        val trusted = accuracy != null && accuracy <= TripMotionPolicy.TRUSTED_HORIZONTAL_ACCURACY_M
        val result = when {
            !state.hasLocationPermission || !preciseGranted -> SaveSpotResult.ApproximateOnly
            latitude == null || longitude == null || !trusted -> SaveSpotResult.NoFix
            repository.snapshot.value.isFull -> SaveSpotResult.Full
            else -> SaveSpotResult.Saved(buildSpot(state, latitude, longitude, accuracy, label, nowMillis))
        }
        if (result is SaveSpotResult.Saved) {
            repository.upsert(result.spot)
            repository.setActive(result.spot.id)
            publisher.publish(repository.snapshot.value)
        }
        return result
    }

    @Suppress("LongParameterList") // the fix fields are already unpacked and null-checked by the caller
    private fun buildSpot(
        state: TouristDashboardState,
        latitude: Double,
        longitude: Double,
        accuracy: Float?,
        label: String,
        nowMillis: Long,
    ): SavedSpot {
        val gpsAltitude = state.altitudeMeters
        val gpsReference = state.gpsAltitudeIsEllipsoid
        val baroAltitude = state.pressure.baroAltitudeMeters
        val altitude = when {
            gpsAltitude != null && gpsReference != null -> Triple(
                gpsAltitude,
                SpotAltitudeSource.GPS,
                if (gpsReference) SpotAltitudeReference.ELLIPSOID else SpotAltitudeReference.MSL,
            )
            baroAltitude != null -> Triple(baroAltitude, SpotAltitudeSource.BAROMETRIC, SpotAltitudeReference.PRESSURE)
            else -> null
        }
        return SavedSpot(
            id = UUID.randomUUID().toString(),
            label = label.trim().take(SavedSpotsSnapshot.MAX_LABEL_LENGTH),
            latitude = latitude,
            longitude = longitude,
            accuracyMeters = accuracy,
            altitudeMeters = altitude?.first,
            altitudeSource = altitude?.second,
            altitudeReference = altitude?.third,
            origin = SpotOrigin.PHONE,
            savedAtMillis = nowMillis,
            modifiedAtMillis = nowMillis,
        )
    }
}
