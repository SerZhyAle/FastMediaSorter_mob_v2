package com.sza.fastmediasorter.wear.domain.model

import com.google.gson.annotations.SerializedName

/**
 * What the phone asks this pair's watch about the files the watch stores, and what comes back.
 *
 * Mirrored verbatim in the other module's copy of this file. The modules share no code, so the wire
 * names below are the whole contract; each one is pinned because R8 may rename the property behind it.
 */
data class WearWatchFilesRequest(
    /** Echoed by the answer, so a late page of an abandoned request is never read as the current one. */
    @SerializedName("requestId") val requestId: String,

    /** Browse only: how many rows the phone already holds. Null asks for the first page. */
    @SerializedName("offset") val offset: Int? = null,

    /** Open only: the [WearWatchFilesItem.token] of the wanted file. */
    @SerializedName("itemToken") val itemToken: String? = null
)

/** One file the watch offers. [token] is opaque to the phone and is only ever sent back. */
data class WearWatchFilesItem(
    @SerializedName("token") val token: String,
    @SerializedName("name") val name: String,
    @SerializedName("mimeType") val mimeType: String? = null,
    @SerializedName("sizeBytes") val sizeBytes: Long,
    @SerializedName("modifiedAtMillis") val modifiedAtMillis: Long
)

/** What the watch did with a [WearWatchFilesRequest]. A value the reader does not know arrives as null. */
enum class WearWatchFilesStatus {
    @SerializedName("OK")
    OK,

    /** The watch app may not read the watch's media, and it holds no received file it could offer. */
    @SerializedName("MEDIA_ACCESS_MISSING")
    MEDIA_ACCESS_MISSING,

    /** The requested file is no longer on the watch. */
    @SerializedName("NOT_FOUND")
    NOT_FOUND,

    /** The requested file is over the ceiling the bridge carries. */
    @SerializedName("TOO_LARGE")
    TOO_LARGE,

    @SerializedName("FAILED")
    FAILED
}

/**
 * The watch's answer. [items] and [nextOffset] belong to a browse, [sizeBytes] to an open; every
 * optional field is nullable because Gson leaves an absent one null whatever the declaration says.
 */
data class WearWatchFilesPage(
    @SerializedName("requestId") val requestId: String,
    @SerializedName("status") val status: WearWatchFilesStatus?,
    @SerializedName("items") val items: List<WearWatchFilesItem>? = null,

    /** The offset of the next page, or null when this one is the last. */
    @SerializedName("nextOffset") val nextOffset: Int? = null,

    /** The measured length the channel is about to carry; negative when the watch cannot tell. */
    @SerializedName("sizeBytes") val sizeBytes: Long? = null
)
