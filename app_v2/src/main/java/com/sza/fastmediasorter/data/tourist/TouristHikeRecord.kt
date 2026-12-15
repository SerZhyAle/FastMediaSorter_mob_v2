package com.sza.fastmediasorter.data.tourist

import com.google.gson.annotations.SerializedName
import com.sza.fastmediasorter.domain.model.tourist.ElevationSource
import com.sza.fastmediasorter.domain.model.tourist.TouristHike
import com.sza.fastmediasorter.domain.model.tourist.TouristHikeSource

/**
 * FMSAND-5666: the stored form of one saved hike.
 *
 * Every field is nullable and named explicitly: Gson fills absent fields with null regardless of Kotlin
 * types, and R8 would otherwise rename the keys between releases. A later optional metric is a new
 * nullable field, which older records simply lack.
 */
internal data class TouristHikeRecord(
    @SerializedName("id") val id: String? = null,
    @SerializedName("source") val source: String? = null,
    @SerializedName("title") val title: String? = null,
    @SerializedName("started_at") val startedAtMillis: Long? = null,
    @SerializedName("ended_at") val endedAtMillis: Long? = null,
    @SerializedName("distance_m") val distanceMeters: Double? = null,
    @SerializedName("gain_m") val gainMeters: Double? = null,
    @SerializedName("loss_m") val lossMeters: Double? = null,
    @SerializedName("moving_ms") val movingMillis: Long? = null,
    @SerializedName("max_speed_kmh") val maxSpeedKmh: Float? = null,
    @SerializedName("elevation_source") val elevationSource: String? = null,
    @SerializedName("steps") val steps: Long? = null,
) {

    /** Null for a record missing its id, source or time marks: such a hike cannot be shown honestly. */
    fun toDomain(): TouristHike? {
        val hikeId = id?.takeIf { it.isNotBlank() }
        val hikeSource = source?.let { name -> TouristHikeSource.entries.firstOrNull { it.name == name } }
        val marks = startedAtMillis?.let { start -> endedAtMillis?.let { end -> start to end } }
        if (hikeId == null || hikeSource == null || marks == null) return null
        val (start, end) = marks
        return TouristHike(
            id = hikeId,
            source = hikeSource,
            title = title.orEmpty(),
            startedAtMillis = start,
            endedAtMillis = end,
            distanceMeters = distanceMeters ?: 0.0,
            gainMeters = gainMeters ?: 0.0,
            lossMeters = lossMeters ?: 0.0,
            movingMillis = movingMillis ?: 0L,
            maxSpeedKmh = maxSpeedKmh ?: 0f,
            elevationSource = elevationSource?.let { name -> ElevationSource.entries.firstOrNull { it.name == name } },
            steps = steps,
        )
    }

    companion object {
        fun fromDomain(hike: TouristHike): TouristHikeRecord = TouristHikeRecord(
            id = hike.id,
            source = hike.source.name,
            title = hike.title,
            startedAtMillis = hike.startedAtMillis,
            endedAtMillis = hike.endedAtMillis,
            distanceMeters = hike.distanceMeters,
            gainMeters = hike.gainMeters,
            lossMeters = hike.lossMeters,
            movingMillis = hike.movingMillis,
            maxSpeedKmh = hike.maxSpeedKmh,
            elevationSource = hike.elevationSource?.name,
            steps = hike.steps,
        )
    }
}
