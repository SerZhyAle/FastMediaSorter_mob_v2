package com.sza.fastmediasorter.wear.data.wear

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import com.google.gson.JsonParser
import com.google.gson.annotations.SerializedName
import com.sza.core.exchange.circle.CircleCrypto
import com.sza.core.exchange.e2e.E2eBytes

/**
 * One-shot Wear Data Layer message carrying a `circle-join:<linkId>` (`method: "watch"`) HPKE Auth box
 * from the linked phone to this watch (DEVICE-EXCHANGE 1.43 section 8.2, item CG).
 *
 * Never stored as a persistent DataItem, never carries a password, and never prints [boxJson] or [linkId]
 * in clear to logs. Mirrored verbatim from the phone module's copy.
 */
data class WearCircleJoinPayload(
    @SerializedName("requestId") val requestId: String,
    @SerializedName("formatVersion") val formatVersion: Int = FORMAT_VERSION,
    @SerializedName("linkId") val linkId: String,
    @SerializedName("watchDeviceId") val watchDeviceId: String,
    @SerializedName("phoneDeviceId") val phoneDeviceId: String,
    @SerializedName("phoneE2eKem") val phoneE2eKem: String,
    @SerializedName("boxJson") val boxJson: String,
) {
    override fun toString(): String =
        "WearCircleJoinPayload(requestId=$requestId, formatVersion=$formatVersion, " +
            "linkIdHash=${WearCircleJoinCodec.hashLogId(linkId)})"

    companion object {
        const val FORMAT_VERSION: Int = 1
    }
}

/** Watch-to-phone answer for one [WearCircleJoinPayload]. */
data class WearCircleJoinAck(
    @SerializedName("requestId") val requestId: String,
    @SerializedName("joined") val joined: Boolean,
    @SerializedName("reason") val reason: String? = null,
)

/**
 * Watch-to-phone one-shot request sent when the watch app opens with an enrolled `STRICT` entry,
 * allowing an already-linked phone to push a fresh one-shot [WearCircleJoinPayload] automatically.
 */
data class WearCircleAutoJoinRequest(
    @SerializedName("requestId") val requestId: String,
    @SerializedName("formatVersion") val formatVersion: Int = FORMAT_VERSION,
    @SerializedName("entryIdentity") val entryIdentity: String,
    @SerializedName("watchDeviceId") val watchDeviceId: String,
    @SerializedName("watchE2eKem") val watchE2eKem: String,
) {
    override fun toString(): String =
        "WearCircleAutoJoinRequest(requestId=$requestId, formatVersion=$formatVersion, " +
            "watchDeviceId=$watchDeviceId)"

    companion object {
        const val FORMAT_VERSION: Int = 1
    }
}

/** Shared refusal tokens for one-shot watch circle join handover. */
object WearCircleJoinReasons {
    const val MALFORMED = "malformed"
    const val UNSUPPORTED_VERSION = "unsupported_version"
    const val ENTRY_NOT_FOUND = "entry_not_found"
    const val KEY_CHANGED = "key_changed"
    const val VERIFICATION_FAILED = "verification_failed"
    const val NOT_STORED = "not_stored"
    const val NOT_LINKED = "not_linked"
    const val COMPANION_OFF = "companion_off"
    const val BAD_KEY = "bad_key"
    const val BEHIND = "behind"
    const val REMOVED = "removed"
}

/** Result of parsing one incoming [WearCircleJoinPayload]. Never throws. */
sealed interface WearCircleJoinParseResult {
    data class Parsed(val payload: WearCircleJoinPayload) : WearCircleJoinParseResult

    data class UnsupportedVersion(val version: Int, val requestId: String) : WearCircleJoinParseResult

    data object Malformed : WearCircleJoinParseResult
}

/** Reads and writes one-shot circle-join messages on the Wear Data Layer. */
object WearCircleJoinCodec {

    private const val LOG_HASH_BYTES = 4
    private val gson: Gson = GsonBuilder().disableHtmlEscaping().create()

    fun parse(bytes: ByteArray): WearCircleJoinParseResult {
        val payload = runCatching {
            gson.fromJson(String(bytes, Charsets.UTF_8), WearCircleJoinPayload::class.java)
        }.getOrNull()
        val requestId: String? = payload?.requestId
        return when {
            payload == null || requestId.isNullOrBlank() -> WearCircleJoinParseResult.Malformed
            payload.formatVersion != WearCircleJoinPayload.FORMAT_VERSION ->
                WearCircleJoinParseResult.UnsupportedVersion(payload.formatVersion, requestId)
            payload.isComplete() -> WearCircleJoinParseResult.Parsed(payload)
            else -> WearCircleJoinParseResult.Malformed
        }
    }

    fun serialize(payload: WearCircleJoinPayload): ByteArray =
        gson.toJson(payload.copy(formatVersion = WearCircleJoinPayload.FORMAT_VERSION))
            .toByteArray(Charsets.UTF_8)

    fun parseAck(bytes: ByteArray): WearCircleJoinAck? {
        val ack = runCatching {
            gson.fromJson(String(bytes, Charsets.UTF_8), WearCircleJoinAck::class.java)
        }.getOrNull()
        val requestId: String? = ack?.requestId
        return ack?.takeIf { !requestId.isNullOrBlank() }
    }

    fun serializeAck(ack: WearCircleJoinAck): ByteArray =
        gson.toJson(ack).toByteArray(Charsets.UTF_8)

    fun parseAutoJoinRequest(bytes: ByteArray): WearCircleAutoJoinRequest? {
        val req = runCatching {
            gson.fromJson(String(bytes, Charsets.UTF_8), WearCircleAutoJoinRequest::class.java)
        }.getOrNull()
        val required: List<String?> = if (req != null) {
            listOf(req.requestId, req.entryIdentity, req.watchDeviceId, req.watchE2eKem)
        } else {
            emptyList()
        }
        val valid = req != null &&
            req.formatVersion == WearCircleAutoJoinRequest.FORMAT_VERSION &&
            required.none { it.isNullOrBlank() } &&
            CircleCrypto.decodeKem(req.watchE2eKem) != null
        return if (valid) req else null
    }

    fun serializeAutoJoinRequest(request: WearCircleAutoJoinRequest): ByteArray =
        gson.toJson(request.copy(formatVersion = WearCircleAutoJoinRequest.FORMAT_VERSION))
            .toByteArray(Charsets.UTF_8)

    /** First 8 lower-case hex characters of SHA-256(UTF8(id)) per DEVICE-EXCHANGE 1.43 section 67.3. */
    fun hashLogId(id: String): String =
        E2eBytes.hex(E2eBytes.sha256(E2eBytes.utf8(id)).copyOf(LOG_HASH_BYTES))

    private fun WearCircleJoinPayload.isComplete(): Boolean {
        val required: List<String?> = listOf(requestId, linkId, watchDeviceId, phoneDeviceId, phoneE2eKem, boxJson)
        val isJsonObj = runCatching { JsonParser.parseString(boxJson) }
            .getOrNull()?.takeIf(JsonElement::isJsonObject) != null
        return required.none { it.isNullOrBlank() } &&
            CircleCrypto.decodeOrNull(linkId, CircleCrypto.CIRCLE_ID_LENGTH) != null &&
            CircleCrypto.decodeKem(phoneE2eKem) != null &&
            isJsonObj
    }
}
