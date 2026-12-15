package com.sza.fastmediasorter.wear.domain.tourist

// FMSAND-5665: mirror of app_v2 domain/model/tourist/SavedSpot.kt; change both together.

import java.util.concurrent.TimeUnit

/** FMSAND-5665: which sensor supplied a saved spot's altitude. */
enum class WearSpotAltitudeSource { GPS, BAROMETRIC }

/** FMSAND-5665: what the altitude is measured from; only equal references may be subtracted. */
enum class WearSpotAltitudeReference { MSL, ELLIPSOID, PRESSURE }

/** FMSAND-5665: the device that saved the spot; barometric altitudes compare only within one device. */
enum class WearSpotOrigin { PHONE, WATCH }

/**
 * FMSAND-5665: one saved place to walk back to.
 *
 * [id], [modifiedAtMillis] and [deleted] are the merge fields: the watch and the phone each keep a list
 * and exchange it whole, so a rename or a deletion travels as a newer version of the same id, never as
 * an absence that the other side could not tell from "never had it".
 */
data class WearSavedSpot(
    val id: String,
    val label: String,
    val latitude: Double,
    val longitude: Double,
    val accuracyMeters: Float?,
    val altitudeMeters: Double?,
    val altitudeSource: WearSpotAltitudeSource?,
    val altitudeReference: WearSpotAltitudeReference?,
    val origin: WearSpotOrigin,
    val savedAtMillis: Long,
    val modifiedAtMillis: Long,
    val deleted: Boolean = false,
)

/** FMSAND-5665: the stored list plus the spot the return arrow points at. */
data class WearSavedSpotsSnapshot(
    val spots: List<WearSavedSpot> = emptyList(),
    val activeId: String? = null,
) {
    /** Spots the user can see, newest first; deletion marks stay in [spots] for the merge only. */
    val live: List<WearSavedSpot> by lazy {
        spots.filterNot { it.deleted }.sortedByDescending { it.savedAtMillis }
    }

    val active: WearSavedSpot? get() = activeId?.let { id -> live.firstOrNull { it.id == id } }

    /** Counts live spots only, so a pile of deletion marks never blocks a save. */
    val isFull: Boolean get() = live.size >= MAX_LIVE_SPOTS

    companion object {
        const val MAX_LIVE_SPOTS = 50
        const val MAX_LABEL_LENGTH = 40
        val TOMBSTONE_RETENTION_MS: Long = TimeUnit.DAYS.toMillis(30)
    }
}
