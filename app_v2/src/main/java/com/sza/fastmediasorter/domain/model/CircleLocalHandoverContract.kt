package com.sza.fastmediasorter.domain.model

import com.google.gson.JsonElement
import com.google.gson.JsonParser
import com.sza.core.exchange.circle.CircleCrypto
import com.sza.core.exchange.e2e.E2eBytes
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeFrameCodec

/**
 * Pure-JVM contract for interactive same-phone family app handover (`com.sza.action.CIRCLE_LOCAL_HANDOVER`).
 *
 * Distinct Google Play signing keys rule out `sharedUserId` and `protectionLevel="signature"`, so family apps
 * pass only non-secret identity metadata and the HPKE Auth sealed `circle-join:<linkId>` box (`method: "local"`,
 * `proof` omitted per DEVICE-EXCHANGE 1.43 items IU and IX) through an Activity result guarded by an explicit P8
 * confirmation prompt naming the caller app. `circleSecret`, private keys, tokens, and passwords are forbidden.
 */
object CircleLocalHandoverContract {

    const val ACTION = "com.sza.action.CIRCLE_LOCAL_HANDOVER"
    const val FORMAT_VERSION = 1

    const val EXTRA_FORMAT_VERSION = "com.sza.circle.handover.FORMAT_VERSION"
    const val EXTRA_JOINER_DEVICE_ID = "com.sza.circle.handover.JOINER_DEVICE_ID"
    const val EXTRA_JOINER_E2E_KEY = "com.sza.circle.handover.JOINER_E2E_KEY"
    const val EXTRA_JOINER_DISPLAY_NAME = "com.sza.circle.handover.JOINER_DISPLAY_NAME"
    const val EXTRA_JOINER_CAPABILITIES = "com.sza.circle.handover.JOINER_CAPABILITIES"
    const val EXTRA_SERVER_SCOPE = "com.sza.circle.handover.SERVER_SCOPE"

    const val EXTRA_RESULT_FORMAT_VERSION = "com.sza.circle.handover.RESULT_FORMAT_VERSION"
    const val EXTRA_LINK_ID = "com.sza.circle.handover.LINK_ID"
    const val EXTRA_INVITER_DEVICE_ID = "com.sza.circle.handover.INVITER_DEVICE_ID"
    const val EXTRA_INVITER_E2E_KEY = "com.sza.circle.handover.INVITER_E2E_KEY"
    const val EXTRA_JOIN_BOX_JSON = "com.sza.circle.handover.JOIN_BOX_JSON"

    const val MAX_DEVICE_ID_LENGTH = 128
    const val MAX_DISPLAY_NAME_LENGTH = 64
    const val MAX_SERVER_SCOPE_LENGTH = 256
    private const val LOG_HASH_BYTES = 4

    private val REQUIRED_CAPABILITIES = setOf(
        SftpRendezvousDevice.CAPABILITY_E2E_V1,
        SftpRendezvousDevice.CAPABILITY_CIRCLE_V1,
    )

    private val FORBIDDEN_SECRET_KEYS = setOf(
        "circleSecret",
        "circle_secret",
        "com.sza.circle.handover.CIRCLE_SECRET",
        "privateKey",
        "private_key",
        "com.sza.circle.handover.PRIVATE_KEY",
        "deviceToken",
        "device_token",
        "password",
        "pairingCode",
    )

    /** Returns true when an Intent extra key set contains any secret that must never cross IPC. */
    fun hasForbiddenSecretKey(extraKeys: Collection<String>): Boolean =
        extraKeys.any { key -> key in FORBIDDEN_SECRET_KEYS || isSecretLikeKey(key) }

    private fun isSecretLikeKey(key: String): Boolean {
        val lower = key.lowercase()
        return lower.contains("circlesecret") ||
            lower.contains("privatekey") ||
            lower.contains("devicetoken") ||
            lower.contains("linksecret")
    }

    /** First 8 lower-case hex characters of SHA-256(UTF8(id)) per DEVICE-EXCHANGE 1.43 section 67.3. */
    fun hashLogId(id: String): String =
        E2eBytes.hex(E2eBytes.sha256(E2eBytes.utf8(id)).copyOf(LOG_HASH_BYTES))

    fun validateRequest(
        formatVersion: Int,
        joinerDeviceId: String?,
        joinerE2eKey: String?,
        joinerDisplayName: String?,
        joinerCapabilities: List<String>?,
        serverScope: String?,
        extraKeys: Collection<String> = emptyList(),
    ): CircleLocalHandoverValidation {
        val deviceId = joinerDeviceId?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_DEVICE_ID_LENGTH }
        val e2eKey = joinerE2eKey?.trim()?.takeIf { CircleCrypto.decodeKem(it) != null }
        val displayName = joinerDisplayName?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_DISPLAY_NAME_LENGTH }
        val capabilities = joinerCapabilities?.map(String::trim)?.filter(String::isNotEmpty)?.distinct().orEmpty()
        val normalizedScope = serverScope?.trim()?.takeIf(String::isNotEmpty)
        return when {
            hasForbiddenSecretKey(extraKeys) -> CircleLocalHandoverValidation.Invalid("forbidden-secret-key")
            formatVersion != FORMAT_VERSION -> CircleLocalHandoverValidation.Invalid("unsupported-version")
            deviceId == null -> CircleLocalHandoverValidation.Invalid("bad-device-id")
            e2eKey == null -> CircleLocalHandoverValidation.Invalid("bad-e2e-key")
            displayName == null -> CircleLocalHandoverValidation.Invalid("bad-display-name")
            !capabilities.containsAll(REQUIRED_CAPABILITIES) ->
                CircleLocalHandoverValidation.Invalid("missing-capabilities")
            normalizedScope != null && normalizedScope.length > MAX_SERVER_SCOPE_LENGTH ->
                CircleLocalHandoverValidation.Invalid("bad-server-scope")
            else -> CircleLocalHandoverValidation.ValidRequest(
                CircleLocalHandoverRequest(
                    formatVersion = formatVersion,
                    joinerDeviceId = deviceId,
                    joinerE2eKey = e2eKey,
                    joinerDisplayName = displayName,
                    joinerCapabilities = capabilities,
                    serverScope = normalizedScope,
                ),
            )
        }
    }

    fun validateResponse(
        formatVersion: Int,
        linkId: String?,
        inviterDeviceId: String?,
        inviterE2eKey: String?,
        joinBoxJson: String?,
        extraKeys: Collection<String> = emptyList(),
    ): CircleLocalHandoverValidation {
        val cleanLinkId = linkId?.trim()?.takeIf {
            CircleCrypto.decodeOrNull(it, CircleCrypto.CIRCLE_ID_LENGTH) != null
        }
        val deviceId = inviterDeviceId?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_DEVICE_ID_LENGTH }
        val e2eKey = inviterE2eKey?.trim()?.takeIf { CircleCrypto.decodeKem(it) != null }
        val boxText = joinBoxJson?.takeIf {
            it.isNotBlank() && it.toByteArray(Charsets.UTF_8).size <= DeviceExchangeFrameCodec.MAX_CIRCLE_BOX_BYTES
        }
        val parsedBox = boxText?.let {
            runCatching { JsonParser.parseString(it) }.getOrNull()?.takeIf(JsonElement::isJsonObject)
        }
        return when {
            hasForbiddenSecretKey(extraKeys) -> CircleLocalHandoverValidation.Invalid("forbidden-secret-key")
            formatVersion != FORMAT_VERSION -> CircleLocalHandoverValidation.Invalid("unsupported-version")
            cleanLinkId == null -> CircleLocalHandoverValidation.Invalid("bad-link-id")
            deviceId == null -> CircleLocalHandoverValidation.Invalid("bad-inviter-id")
            e2eKey == null -> CircleLocalHandoverValidation.Invalid("bad-inviter-key")
            boxText == null -> CircleLocalHandoverValidation.Invalid("bad-box-size")
            parsedBox == null -> CircleLocalHandoverValidation.Invalid("bad-box-json")
            parsedBox.asJsonObject.size() == 0 -> CircleLocalHandoverValidation.Invalid("empty-box-json")
            else -> CircleLocalHandoverValidation.ValidResponse(
                CircleLocalHandoverResponse(
                    formatVersion = formatVersion,
                    linkId = cleanLinkId,
                    inviterDeviceId = deviceId,
                    inviterE2eKey = e2eKey,
                    joinBoxJson = boxText,
                ),
            )
        }
    }
}

/** Validated request payload sent by the joining family app. Contains zero secrets. */
data class CircleLocalHandoverRequest(
    val formatVersion: Int = CircleLocalHandoverContract.FORMAT_VERSION,
    val joinerDeviceId: String,
    val joinerE2eKey: String,
    val joinerDisplayName: String,
    val joinerCapabilities: List<String>,
    val serverScope: String? = null,
)

/** Validated result payload returned by the inviter family app. Contains only the sealed box and inviter identity. */
data class CircleLocalHandoverResponse(
    val formatVersion: Int = CircleLocalHandoverContract.FORMAT_VERSION,
    val linkId: String,
    val inviterDeviceId: String,
    val inviterE2eKey: String,
    val joinBoxJson: String,
) {
    // Redact linkId and omit the sealed box JSON from logs (DEVICE-EXCHANGE 1.43 section 67.3).
    override fun toString(): String =
        "CircleLocalHandoverResponse(linkHash=${CircleLocalHandoverContract.hashLogId(linkId)}, " +
            "inviterDeviceId=$inviterDeviceId)"
}

/** Validation outcome for same-phone handover request and response payloads. */
sealed interface CircleLocalHandoverValidation {
    data class ValidRequest(val request: CircleLocalHandoverRequest) : CircleLocalHandoverValidation
    data class ValidResponse(val response: CircleLocalHandoverResponse) : CircleLocalHandoverValidation
    data class Invalid(val reason: String) : CircleLocalHandoverValidation
}
