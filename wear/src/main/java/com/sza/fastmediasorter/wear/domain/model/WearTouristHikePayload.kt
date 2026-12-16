package com.sza.fastmediasorter.wear.domain.model

import com.google.gson.annotations.SerializedName

// FMSAND-5666: keys pinned - mirrored in both modules, and the phone is the minified side.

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
