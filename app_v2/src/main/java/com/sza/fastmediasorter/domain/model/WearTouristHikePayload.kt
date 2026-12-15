package com.sza.fastmediasorter.domain.model

import com.google.gson.annotations.SerializedName
import com.sza.fastmediasorter.domain.model.tourist.ElevationSource
import com.sza.fastmediasorter.domain.model.tourist.TouristHike
import com.sza.fastmediasorter.domain.model.tourist.TouristHikeSource

// FMSAND-5666: keys pinned - mirrored in the watch module, and the phone is the minified side.

/** FMSAND-5666: one hike the watch saved, sent as its own Data Item until the phone acknowledges it. */
data class WearTouristHikePayload(
    @SerializedName("id") val id: String?,
    @SerializedName("title") val title: String?,
    @SerializedName("startedAtMillis") val startedAtMillis: Long,
    @SerializedName("endedAtMillis") val endedAtMillis: Long,
    @SerializedName("distanceMeters") val distanceMeters: Double,
    @SerializedName("gainMeters") val gainMeters: Double,
    @SerializedName("lossMeters") val lossMeters: Double,
    @SerializedName("movingMillis") val movingMillis: Long,
    @SerializedName("maxSpeedKmh") val maxSpeedKmh: Float,
    @SerializedName("elevationSource") val elevationSource: String?,
    @SerializedName("steps") val steps: Long?,
)

/** FMSAND-5666: the ids of the watch hikes the phone's log holds; the watch drops their Data Items. */
data class WearTouristHikeAckPayload(
    @SerializedName("ids") val ids: List<String>?,
    @SerializedName("sentAtMs") val sentAtMs: Long,
)

/** A hike without an id or a title cannot be imported idempotently or listed, so it is skipped. */
fun WearTouristHikePayload.toTouristHikeOrNull(): TouristHike? {
    val hikeId = id?.takeIf { it.isNotBlank() }
    val hikeTitle = title?.takeIf { it.isNotBlank() }
    if (hikeId == null || hikeTitle == null) return null
    return TouristHike(
        id = hikeId,
        source = TouristHikeSource.WATCH,
        title = hikeTitle,
        startedAtMillis = startedAtMillis,
        endedAtMillis = endedAtMillis,
        distanceMeters = distanceMeters,
        gainMeters = gainMeters,
        lossMeters = lossMeters,
        movingMillis = movingMillis,
        maxSpeedKmh = maxSpeedKmh,
        elevationSource = ElevationSource.entries.firstOrNull { it.name == elevationSource },
        steps = steps,
    )
}
