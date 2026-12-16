package com.sza.fastmediasorter.wear.domain.model

import com.google.gson.annotations.SerializedName
import com.sza.fastmediasorter.wear.domain.tourist.WearSavedSpot
import com.sza.fastmediasorter.wear.domain.tourist.WearSpotAltitudeReference
import com.sza.fastmediasorter.wear.domain.tourist.WearSpotAltitudeSource
import com.sza.fastmediasorter.wear.domain.tourist.WearSpotOrigin

// FMSAND-5665: keys pinned - mirrored in both modules, and the phone is the minified side.

/**
 * FMSAND-5665: one device's whole saved-spot set, deletion marks included. The arrow's active spot is
 * never sent: each device chooses its own target.
 */
data class WearTouristSpotsPayload(
    @SerializedName("spots") val spots: List<WearTouristSpotWire>?,
    @SerializedName("sentAtMs") val sentAtMs: Long,
)

/** FMSAND-5665: a saved spot on the wire; enums travel by name so an unknown one is skipped, not guessed. */
data class WearTouristSpotWire(
    @SerializedName("id") val id: String?,
    @SerializedName("label") val label: String?,
    @SerializedName("latitude") val latitude: Double,
    @SerializedName("longitude") val longitude: Double,
    @SerializedName("accuracyMeters") val accuracyMeters: Float?,
    @SerializedName("altitudeMeters") val altitudeMeters: Double?,
    @SerializedName("altitudeSource") val altitudeSource: String?,
    @SerializedName("altitudeReference") val altitudeReference: String?,
    @SerializedName("origin") val origin: String?,
    @SerializedName("savedAtMillis") val savedAtMillis: Long,
    @SerializedName("modifiedAtMillis") val modifiedAtMillis: Long,
    @SerializedName("deleted") val deleted: Boolean,
)

fun WearSavedSpot.toWire(): WearTouristSpotWire = WearTouristSpotWire(
    id = id,
    label = label,
    latitude = latitude,
    longitude = longitude,
    accuracyMeters = accuracyMeters,
    altitudeMeters = altitudeMeters,
    altitudeSource = altitudeSource?.name,
    altitudeReference = altitudeReference?.name,
    origin = origin.name,
    savedAtMillis = savedAtMillis,
    modifiedAtMillis = modifiedAtMillis,
    deleted = deleted,
)

/** Null for an entry this build cannot represent faithfully; the caller skips it. */
fun WearTouristSpotWire.toWearSavedSpotOrNull(): WearSavedSpot? {
    val spotId = id?.takeIf { it.isNotBlank() }
    val spotOrigin = enumOrNull<WearSpotOrigin>(origin)
    val source = enumOrNull<WearSpotAltitudeSource>(altitudeSource)
    val reference = enumOrNull<WearSpotAltitudeReference>(altitudeReference)
    val unknownAltitude = (altitudeSource != null && source == null) ||
        (altitudeReference != null && reference == null)
    if (spotId == null || spotOrigin == null || unknownAltitude) return null
    return WearSavedSpot(
        id = spotId,
        label = label.orEmpty(),
        latitude = latitude,
        longitude = longitude,
        accuracyMeters = accuracyMeters,
        altitudeMeters = altitudeMeters,
        altitudeSource = source,
        altitudeReference = reference,
        origin = spotOrigin,
        savedAtMillis = savedAtMillis,
        modifiedAtMillis = modifiedAtMillis,
        deleted = deleted,
    )
}

private inline fun <reified T : Enum<T>> enumOrNull(name: String?): T? =
    enumValues<T>().firstOrNull { it.name == name }
