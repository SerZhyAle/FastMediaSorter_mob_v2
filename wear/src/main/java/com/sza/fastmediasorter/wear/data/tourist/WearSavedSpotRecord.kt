package com.sza.fastmediasorter.wear.data.tourist

// FMSAND-5665: mirror of app_v2 data/tourist/SavedSpotRecord.kt; change both together.

import com.google.gson.annotations.SerializedName
import com.sza.fastmediasorter.wear.domain.tourist.WearSavedSpot
import com.sza.fastmediasorter.wear.domain.tourist.WearSpotAltitudeReference
import com.sza.fastmediasorter.wear.domain.tourist.WearSpotAltitudeSource
import com.sza.fastmediasorter.wear.domain.tourist.WearSpotOrigin

/**
 * FMSAND-5665: the stored form of one saved spot.
 *
 * Every field is nullable and named explicitly: Gson fills absent fields with null regardless of Kotlin
 * types, and R8 would otherwise rename the keys between releases. Enums travel as their `name`.
 */
internal data class WearSavedSpotRecord(
    @SerializedName("id") val id: String? = null,
    @SerializedName("label") val label: String? = null,
    @SerializedName("lat") val latitude: Double? = null,
    @SerializedName("lon") val longitude: Double? = null,
    @SerializedName("acc") val accuracyMeters: Float? = null,
    @SerializedName("alt") val altitudeMeters: Double? = null,
    @SerializedName("alt_src") val altitudeSource: String? = null,
    @SerializedName("alt_ref") val altitudeReference: String? = null,
    @SerializedName("origin") val origin: String? = null,
    @SerializedName("saved_at") val savedAtMillis: Long? = null,
    @SerializedName("modified_at") val modifiedAtMillis: Long? = null,
    @SerializedName("deleted") val deleted: Boolean? = null,
) {

    /** Null for a record missing its id or a coordinate, or naming an enum value this build lacks. */
    fun toDomain(): WearSavedSpot? {
        val spotId = id?.takeIf { it.isNotBlank() }
        val spotOrigin = origin?.let { name -> WearSpotOrigin.entries.firstOrNull { it.name == name } }
        val source = altitudeSource?.let { name -> WearSpotAltitudeSource.entries.firstOrNull { it.name == name } }
        val reference = altitudeReference?.let { name ->
            WearSpotAltitudeReference.entries.firstOrNull { it.name == name }
        }
        val altitudeEnumsKnown = resolvedOrAbsent(altitudeSource, source) &&
            resolvedOrAbsent(altitudeReference, reference)
        val position = latitude?.let { lat -> longitude?.let { lon -> lat to lon } }?.takeIf { altitudeEnumsKnown }
        if (spotId == null || position == null || spotOrigin == null) return null
        val saved = savedAtMillis ?: 0L
        return WearSavedSpot(
            id = spotId,
            label = label.orEmpty(),
            latitude = position.first,
            longitude = position.second,
            accuracyMeters = accuracyMeters,
            altitudeMeters = altitudeMeters,
            altitudeSource = source,
            altitudeReference = reference,
            origin = spotOrigin,
            savedAtMillis = saved,
            modifiedAtMillis = modifiedAtMillis ?: saved,
            deleted = deleted == true,
        )
    }

    private fun resolvedOrAbsent(stored: String?, resolved: Enum<*>?): Boolean = stored == null || resolved != null

    companion object {
        fun fromDomain(spot: WearSavedSpot): WearSavedSpotRecord = WearSavedSpotRecord(
            id = spot.id,
            label = spot.label,
            latitude = spot.latitude,
            longitude = spot.longitude,
            accuracyMeters = spot.accuracyMeters,
            altitudeMeters = spot.altitudeMeters,
            altitudeSource = spot.altitudeSource?.name,
            altitudeReference = spot.altitudeReference?.name,
            origin = spot.origin.name,
            savedAtMillis = spot.savedAtMillis,
            modifiedAtMillis = spot.modifiedAtMillis,
            deleted = spot.deleted,
        )
    }
}
