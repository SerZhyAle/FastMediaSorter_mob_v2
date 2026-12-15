package com.sza.fastmediasorter.wear.domain.model

import androidx.annotation.Keep
import com.google.gson.annotations.SerializedName

/**
 * FMSAND-5668: Data Layer wire contract carrying the phone's Tourist tile order and hidden set.
 * Mirrored verbatim from `app_v2`; R8-safe via `@Keep` and `@SerializedName`.
 */
@Keep
data class WearTouristTilesPayload(
    @SerializedName("orderedNames") val orderedNames: List<String>?,
    @SerializedName("hiddenNames") val hiddenNames: List<String>?,
    @SerializedName("updatedAtMs") val updatedAtMs: Long,
)
