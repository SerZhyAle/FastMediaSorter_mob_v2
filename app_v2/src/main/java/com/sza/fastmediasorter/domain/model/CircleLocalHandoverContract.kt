package com.sza.fastmediasorter.domain.model

import com.google.gson.JsonElement
import com.google.gson.JsonParser
import com.sza.core.exchange.circle.CircleCrypto
import com.sza.core.exchange.e2e.E2eBytes
import com.sza.fastmediasorter.core.security.PrivateDiagnosticValues
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeFrameCodec
import java.util.Locale

/**
 * Pure-JVM contract for interactive same-phone family app handover (`com.sza.action.CIRCLE_LOCAL_HANDOVER`).
 *
 * Distinct Google Play signing keys rule out `sharedUserId` and `protectionLevel="signature"`, so family apps
 * pass identity metadata and the HPKE Auth sealed `circle-join:<linkId>` box (`method: "local"`, `proof` omitted
 * per DEVICE-EXCHANGE 1.43 items IU/IX) through an Activity result guarded by an explicit P8 confirmation prompt
 * naming the caller app. Under v2 (DEVICE-EXCHANGE 1.60 section 81 item KB), `EXTRA_PAIRING_CODE` is allowed
 * strictly in the v2 Activity result returned directly to `callingActivity`. `circleSecret`, private keys, tokens,
 * passwords, and `linkSecret` remain forbidden everywhere.
 */
object CircleLocalHandoverContract {

    const val ACTION = "com.sza.action.CIRCLE_LOCAL_HANDOVER"
    const val FORMAT_VERSION = 1
    const val FORMAT_VERSION_V1 = 1
    const val FORMAT_VERSION_V2 = 2

    const val EXTRA_FORMAT_VERSION = "com.sza.circle.handover.FORMAT_VERSION"
    const val EXTRA_NEEDS_ENROLL = "com.sza.circle.handover.NEEDS_ENROLL"
    const val EXTRA_JOINER_DEVICE_ID = "com.sza.circle.handover.JOINER_DEVICE_ID"
    const val EXTRA_JOINER_E2E_KEY = "com.sza.circle.handover.JOINER_E2E_KEY"
    const val EXTRA_JOINER_DISPLAY_NAME = "com.sza.circle.handover.JOINER_DISPLAY_NAME"
    const val EXTRA_JOINER_CAPABILITIES = "com.sza.circle.handover.JOINER_CAPABILITIES"
    const val EXTRA_SERVER_SCOPE = "com.sza.circle.handover.SERVER_SCOPE"
    const val EXTRA_REPAIR = "com.sza.circle.handover.REPAIR"

    const val EXTRA_RESULT_FORMAT_VERSION = "com.sza.circle.handover.RESULT_FORMAT_VERSION"
    const val EXTRA_LINK_ID = "com.sza.circle.handover.LINK_ID"
    const val EXTRA_INVITER_DEVICE_ID = "com.sza.circle.handover.INVITER_DEVICE_ID"
    const val EXTRA_INVITER_E2E_KEY = "com.sza.circle.handover.INVITER_E2E_KEY"
    const val EXTRA_JOIN_BOX_JSON = "com.sza.circle.handover.JOIN_BOX_JSON"
    const val EXTRA_ENDPOINT = "com.sza.circle.handover.ENDPOINT"
    const val EXTRA_CERTIFICATE_FINGERPRINT = "com.sza.circle.handover.CERTIFICATE_FINGERPRINT"
    const val EXTRA_LOGIN = "com.sza.circle.handover.LOGIN"
    const val EXTRA_PAIRING_CODE = "com.sza.circle.handover.PAIRING_CODE"

    const val MAX_DEVICE_ID_LENGTH = 128
    const val MAX_DISPLAY_NAME_LENGTH = 64
    const val MAX_SERVER_SCOPE_LENGTH = 256
    const val MAX_ENDPOINT_LENGTH = 256
    const val MAX_FINGERPRINT_LENGTH = 128
    const val PAIRING_CODE_LENGTH = 8
    private const val LOG_HASH_BYTES = 4

    private val CROCKFORD_PAIRING_CODE = Regex("^[0-9A-HJKMNP-TV-Z]{$PAIRING_CODE_LENGTH}$")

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
        "pairing_code",
        EXTRA_PAIRING_CODE,
    )

    /** Returns true when [code] is an 8-character Crockford base32 pairing code (section 5.3). */
    fun isValidPairingCode(code: String?): Boolean = normalizePairingCode(code) != null

    /** Normalizes [code] to upper-case 8-char Crockford base32, or null if malformed. */
    fun normalizePairingCode(code: String?): String? =
        code?.trim()?.uppercase(Locale.ROOT)?.takeIf(CROCKFORD_PAIRING_CODE::matches)

    /** Returns true when an Intent extra key set contains any secret that must never cross IPC. */
    fun hasForbiddenSecretKey(extraKeys: Collection<String>): Boolean =
        hasForbiddenSecretKey(extraKeys, allowV2PairingCode = false)

    /**
     * Checks [extraKeys] for forbidden secret keys. Only v2 Activity results may set [allowV2PairingCode]
     * to permit the exact namespaced [EXTRA_PAIRING_CODE] key; unnamespaced variants stay forbidden.
     */
    fun hasForbiddenSecretKey(extraKeys: Collection<String>, allowV2PairingCode: Boolean): Boolean =
        extraKeys.any { key ->
            val allowedPairingExtra = allowV2PairingCode && key == EXTRA_PAIRING_CODE
            !allowedPairingExtra && (key in FORBIDDEN_SECRET_KEYS || isSecretLikeKey(key))
        }

    private fun isSecretLikeKey(key: String): Boolean {
        val lower = key.lowercase(Locale.ROOT)
        return lower.contains("circlesecret") ||
            lower.contains("circle_secret") ||
            lower.contains("privatekey") ||
            lower.contains("private_key") ||
            lower.contains("devicetoken") ||
            lower.contains("device_token") ||
            lower.contains("linksecret") ||
            lower.contains("link_secret") ||
            lower.contains("password") ||
            lower.contains("pairingcode") ||
            lower.contains("pairing_code")
    }

    /** First 8 lower-case hex characters of SHA-256(UTF8(id)) per DEVICE-EXCHANGE 1.43 section 67.3. */
    fun hashLogId(id: String): String =
        E2eBytes.hex(E2eBytes.sha256(E2eBytes.utf8(id)).copyOf(LOG_HASH_BYTES))

    @Suppress("LongParameterList")
    fun validateRequest(
        formatVersion: Int,
        joinerDeviceId: String?,
        joinerE2eKey: String?,
        joinerDisplayName: String?,
        joinerCapabilities: List<String>?,
        serverScope: String?,
        extraKeys: Collection<String> = emptyList(),
        needsEnroll: Boolean = false,
        repair: Boolean = false,
    ): CircleLocalHandoverValidation {
        val deviceId = joinerDeviceId?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_DEVICE_ID_LENGTH }
        val e2eKey = joinerE2eKey?.trim()?.takeIf { CircleCrypto.decodeKem(it) != null }
        val displayName = joinerDisplayName?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_DISPLAY_NAME_LENGTH }
        val capabilities = joinerCapabilities?.map(String::trim)?.filter(String::isNotEmpty)?.distinct().orEmpty()
        val normalizedScope = serverScope?.trim()?.takeIf(String::isNotEmpty)
        val versionFailure = validateRequestVersionAndScope(formatVersion, needsEnroll, normalizedScope)
        return when {
            hasForbiddenSecretKey(extraKeys, allowV2PairingCode = false) ->
                CircleLocalHandoverValidation.Invalid("forbidden-secret-key")
            versionFailure != null -> CircleLocalHandoverValidation.Invalid(versionFailure)
            deviceId == null -> CircleLocalHandoverValidation.Invalid("bad-device-id")
            e2eKey == null -> CircleLocalHandoverValidation.Invalid("bad-e2e-key")
            displayName == null -> CircleLocalHandoverValidation.Invalid("bad-display-name")
            !capabilities.containsAll(REQUIRED_CAPABILITIES) ->
                CircleLocalHandoverValidation.Invalid("missing-capabilities")
            else -> CircleLocalHandoverValidation.ValidRequest(
                CircleLocalHandoverRequest(
                    formatVersion = formatVersion,
                    needsEnroll = needsEnroll,
                    joinerDeviceId = deviceId,
                    joinerE2eKey = e2eKey,
                    joinerDisplayName = displayName,
                    joinerCapabilities = capabilities,
                    serverScope = normalizedScope,
                    repair = repair,
                ),
            )
        }
    }

    private fun validateRequestVersionAndScope(
        formatVersion: Int,
        needsEnroll: Boolean,
        normalizedScope: String?,
    ): String? = when (formatVersion) {
        FORMAT_VERSION_V1 -> when {
            needsEnroll -> "unexpected-needs-enroll"
            normalizedScope != null && normalizedScope.length > MAX_SERVER_SCOPE_LENGTH -> "bad-server-scope"
            else -> null
        }
        FORMAT_VERSION_V2 -> when {
            !needsEnroll -> "missing-needs-enroll"
            normalizedScope != null -> "unexpected-server-scope"
            else -> null
        }
        else -> "unsupported-version"
    }

    @Suppress("LongParameterList")
    fun validateResponse(
        formatVersion: Int,
        linkId: String?,
        inviterDeviceId: String?,
        inviterE2eKey: String?,
        joinBoxJson: String?,
        extraKeys: Collection<String> = emptyList(),
        endpoint: String? = null,
        certificateFingerprint: String? = null,
        login: String? = null,
        pairingCode: String? = null,
    ): CircleLocalHandoverValidation {
        val allowV2PairingCode = formatVersion == FORMAT_VERSION_V2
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
        val baseFailure = when {
            hasForbiddenSecretKey(extraKeys, allowV2PairingCode = allowV2PairingCode) -> "forbidden-secret-key"
            formatVersion != FORMAT_VERSION_V1 && formatVersion != FORMAT_VERSION_V2 -> "unsupported-version"
            cleanLinkId == null -> "bad-link-id"
            deviceId == null -> "bad-inviter-id"
            e2eKey == null -> "bad-inviter-key"
            boxText == null -> "bad-box-size"
            parsedBox == null -> "bad-box-json"
            parsedBox.asJsonObject.size() == 0 -> "empty-box-json"
            else -> null
        }
        if (baseFailure != null) {
            return CircleLocalHandoverValidation.Invalid(baseFailure)
        }
        val base = CircleLocalHandoverResponse(
            formatVersion = formatVersion,
            linkId = requireNotNull(cleanLinkId),
            inviterDeviceId = requireNotNull(deviceId),
            inviterE2eKey = requireNotNull(e2eKey),
            joinBoxJson = requireNotNull(boxText),
        )
        return if (formatVersion == FORMAT_VERSION_V1) {
            validateV1Response(base, endpoint, certificateFingerprint, login, pairingCode)
        } else {
            validateV2Response(base, endpoint, certificateFingerprint, login, pairingCode)
        }
    }

    private fun validateV1Response(
        base: CircleLocalHandoverResponse,
        endpoint: String?,
        certificateFingerprint: String?,
        login: String?,
        pairingCode: String?,
    ): CircleLocalHandoverValidation = when {
        pairingCode != null -> CircleLocalHandoverValidation.Invalid("forbidden-secret-key")
        endpoint != null || certificateFingerprint != null || login != null ->
            CircleLocalHandoverValidation.Invalid("unexpected-enroll-fields")
        else -> CircleLocalHandoverValidation.ValidResponse(base)
    }

    private fun validateV2Response(
        base: CircleLocalHandoverResponse,
        endpoint: String?,
        certificateFingerprint: String?,
        login: String?,
        pairingCode: String?,
    ): CircleLocalHandoverValidation {
        val rawEndpoint = endpoint?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_ENDPOINT_LENGTH }
        val normalizedEndpoint = rawEndpoint?.let(ExchangeEndpoint::parse)?.toString()
        val rawFingerprint = certificateFingerprint?.trim().orEmpty()
        val fingerprintValid = rawFingerprint.isEmpty() || (
            rawFingerprint.length <= MAX_FINGERPRINT_LENGTH &&
                ExchangeConnectionStringCodec.fingerprintBytes(rawFingerprint) != null
            )
        val normalizedFingerprint = rawFingerprint.takeIf(String::isNotEmpty)
        val rawLogin = login?.trim()
        val normalizedLogin = rawLogin?.takeIf(DeviceExchangeAccountEntry::isValidLogin)?.lowercase(Locale.ROOT)
        val normalizedCode = normalizePairingCode(pairingCode)
        return when {
            normalizedEndpoint == null -> CircleLocalHandoverValidation.Invalid("bad-endpoint")
            !fingerprintValid -> CircleLocalHandoverValidation.Invalid("bad-certificate-fingerprint")
            normalizedLogin == null -> CircleLocalHandoverValidation.Invalid("bad-login")
            normalizedCode == null -> CircleLocalHandoverValidation.Invalid("bad-pairing-code")
            else -> CircleLocalHandoverValidation.ValidResponse(
                base.copy(
                    endpoint = normalizedEndpoint,
                    certificateFingerprint = normalizedFingerprint,
                    login = normalizedLogin,
                    pairingCode = normalizedCode,
                ),
            )
        }
    }
}

/** Validated request payload sent by the joining family app. Contains zero secrets. */
data class CircleLocalHandoverRequest(
    val formatVersion: Int = CircleLocalHandoverContract.FORMAT_VERSION,
    val needsEnroll: Boolean = false,
    val joinerDeviceId: String,
    val joinerE2eKey: String,
    val joinerDisplayName: String,
    val joinerCapabilities: List<String>,
    val serverScope: String? = null,
    val repair: Boolean = false,
)

/** Validated result payload returned by the inviter family app. V2 also carries single-use enrolment fields. */
data class CircleLocalHandoverResponse(
    val formatVersion: Int = CircleLocalHandoverContract.FORMAT_VERSION,
    val linkId: String,
    val inviterDeviceId: String,
    val inviterE2eKey: String,
    val joinBoxJson: String,
    val endpoint: String? = null,
    val certificateFingerprint: String? = null,
    val login: String? = null,
    val pairingCode: String? = null,
) {
    init {
        PrivateDiagnosticValues.register(pairingCode, login, endpoint, certificateFingerprint)
    }

    // Redact linkId and omit the sealed box JSON and enrolment secrets from logs (DEVICE-EXCHANGE 1.43 / 1.60).
    override fun toString(): String =
        "CircleLocalHandoverResponse(formatVersion=$formatVersion, " +
            "linkHash=${CircleLocalHandoverContract.hashLogId(linkId)}, " +
            "inviterDeviceId=$inviterDeviceId, hasEnrollPayload=${pairingCode != null})"
}

/** Validation outcome for same-phone handover request and response payloads. */
sealed interface CircleLocalHandoverValidation {
    data class ValidRequest(val request: CircleLocalHandoverRequest) : CircleLocalHandoverValidation
    data class ValidResponse(val response: CircleLocalHandoverResponse) : CircleLocalHandoverValidation
    data class Invalid(val reason: String) : CircleLocalHandoverValidation
}
