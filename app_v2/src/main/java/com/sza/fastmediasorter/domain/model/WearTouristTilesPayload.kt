package com.sza.fastmediasorter.domain.model

import androidx.annotation.Keep
import com.google.gson.annotations.SerializedName
import com.sza.fastmediasorter.domain.model.tourist.TouristTileConfig

/**
 * FMSAND-5668: Data Layer wire contract carrying the phone's Tourist tile order and hidden set.
 * Mirrored verbatim in the watch module; R8-safe via `@Keep` and `@SerializedName`.
 */
@Keep
data class WearTouristTilesPayload(
    @SerializedName("orderedNames") val orderedNames: List<String>?,
    @SerializedName("hiddenNames") val hiddenNames: List<String>?,
    @SerializedName("updatedAtMs") val updatedAtMs: Long,
)

fun TouristTileConfig.toWire(sentAtMs: Long): WearTouristTilesPayload = WearTouristTilesPayload(
    orderedNames = orderedNames,
    hiddenNames = hiddenNames.toList(),
    updatedAtMs = if (updatedAtMillis > 0L) updatedAtMillis else sentAtMs,
)
