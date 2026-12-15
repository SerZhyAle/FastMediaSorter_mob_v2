package com.sza.fastmediasorter.domain.model

import com.google.gson.Gson
import com.google.gson.annotations.SerializedName

/**
 * FMSAND-5642: metadata inside a watch debug ticket ZIP bundle (`meta.json`).
 *
 * Every field carries a safe default because Gson populates fields via reflection and does not
 * enforce Kotlin non-nullability across module boundaries.
 */
data class WearTicketSubmitMeta(
    @SerializedName("requestId") val requestId: String = "",
    @SerializedName("formatVersion") val formatVersion: Int = FORMAT_VERSION,
    @SerializedName("appVersionName") val appVersionName: String = "",
    @SerializedName("appVersionCode") val appVersionCode: Long = 0L,
    @SerializedName("deviceModel") val deviceModel: String = "",
    @SerializedName("androidRelease") val androidRelease: String = "",
    @SerializedName("capturedAtEpochMillis") val capturedAtEpochMillis: Long = 0L,
    @SerializedName("voiceDurationMillis") val voiceDurationMillis: Long = 0L,
    @SerializedName("voiceFileName") val voiceFileName: String = DEFAULT_VOICE_ENTRY
) {
    companion object {
        const val FORMAT_VERSION: Int = 1
        const val META_ENTRY: String = "meta.json"
        const val LOG_ENTRY: String = "watch_log.txt"
        const val DEFAULT_VOICE_ENTRY: String = "watch_voice.m4a"
    }
}

/** FMSAND-5642: phone -> watch acknowledgement for one watch ticket channel submission. */
data class WearTicketSubmitAck(
    @SerializedName("requestId") val requestId: String = "",
    @SerializedName("accepted") val accepted: Boolean = false,
    @SerializedName("packetId") val packetId: String? = null,
    @SerializedName("reason") val reason: String? = null
)

/** What parsing `meta.json` inside a watch ticket bundle produced. */
sealed interface WearTicketMetaParseResult {
    data class Parsed(val meta: WearTicketSubmitMeta) : WearTicketMetaParseResult
    data class UnsupportedVersion(val version: Int) : WearTicketMetaParseResult
    data object Malformed : WearTicketMetaParseResult
}

/** FMSAND-5642: serializes acks and parses watch ticket metadata without throwing. */
object WearTicketSubmitCodec {

    private fun wireGson(gson: Gson): Gson = gson.newBuilder().disableHtmlEscaping().create()

    fun serializeAck(ack: WearTicketSubmitAck, gson: Gson): ByteArray =
        wireGson(gson).toJson(ack).toByteArray(Charsets.UTF_8)

    fun parseMeta(raw: String, gson: Gson): WearTicketMetaParseResult {
        val parsed = runCatching {
            gson.fromJson(raw, WearTicketSubmitMeta::class.java)
        }.getOrNull()
        val requestId: String? = parsed?.requestId
        return when {
            parsed == null || requestId.isNullOrBlank() -> WearTicketMetaParseResult.Malformed
            parsed.formatVersion != WearTicketSubmitMeta.FORMAT_VERSION ->
                WearTicketMetaParseResult.UnsupportedVersion(parsed.formatVersion)
            else -> WearTicketMetaParseResult.Parsed(parsed)
        }
    }
}
