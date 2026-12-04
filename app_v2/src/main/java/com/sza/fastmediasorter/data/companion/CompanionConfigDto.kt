package com.sza.fastmediasorter.data.companion

import com.google.gson.annotations.SerializedName

/**
 * S0421: mirror of the Windows companion `CompanionResourceConfig` schema.
 * Authoritative contract: companion repo `docs/CONFIG_FORMAT.md`.
 * The canonical test vector is frozen on both ends - see CompanionConfigParserTest.
 *
 * S1002: schemaVersion 2 adds optional per-root resource params ([CompanionRootDto]). A v2 field
 * absent == v1 behavior; a v1 file (schemaVersion 1) still parses unchanged.
 */
data class CompanionConfigDto(
    @SerializedName("schemaVersion") val schemaVersion: Int,
    @SerializedName("resourceName") val resourceName: String?,
    @SerializedName("protocol") val protocol: String?,
    /** Ordered: LAN first, then port-forward - try in order. */
    @SerializedName("accessPaths") val accessPaths: List<CompanionAccessPathDto>?,
    @SerializedName("username") val username: String?,
    @SerializedName("password") val password: String?,
    @SerializedName("hostKeyFingerprintSha256") val hostKeyFingerprintSha256: String?,
    @SerializedName("roots") val roots: List<CompanionRootDto>?,
    @SerializedName("createdAt") val createdAt: String?,
    // S1014: optional human-readable connectivity guidance from the companion, shown on connect failure.
    @SerializedName("accessNote") val accessNote: String? = null
)

data class CompanionAccessPathDto(
    @SerializedName("kind") val kind: String?,
    @SerializedName("host") val host: String?,
    @SerializedName("port") val port: Int?,
    /**
     * ANYWHERE-ACCESS section 4.2: set only on a [KIND_RENDEZVOUS_TUNNEL] path, whose host and port
     * name the exchange server. They stay a valid endpoint because every reader shipped before the
     * kind existed validates and tries each path as an SSH endpoint; such a path is written last.
     */
    @SerializedName("shareId") val shareId: String? = null
) {
    companion object {
        const val KIND_LAN = "lan"
        const val KIND_PORT_FORWARD = "portforward"
        const val KIND_RENDEZVOUS_TUNNEL = "rendezvousTunnel"
    }
}

/**
 * One shared root == one imported resource. `virtualPath` + `label` are the frozen v1 fields;
 * every field below is an optional S1002 v2 addition (null == v1 default applied at import).
 *
 * Positional order is contract-frozen: new fields are appended after `label` so existing
 * positional constructor calls stay valid.
 */
data class CompanionRootDto(
    @SerializedName("virtualPath") val virtualPath: String?,
    @SerializedName("label") val label: String?,
    /**
     * S1016: per-root read-only policy. Absent == true (read-only), so pre-S1016 exports and older
     * parsers stay read-only. Additive like accessNote (S1014) / ipv6 - no schemaVersion bump.
     * See [resolveReadOnly] for the write rule.
     */
    @SerializedName("readOnly") val readOnly: Boolean? = null,
    /** Resource profile/type token, e.g. "audio_library"; see [CompanionResourceTokens]. */
    @SerializedName("profile") val profile: String? = null,
    /** Explicit media-type tokens; overrides the profile-derived set when present. */
    @SerializedName("mediaTypes") val mediaTypes: List<String>? = null,
    @SerializedName("scanSubdirectories") val scanSubdirectories: Boolean? = null,
    @SerializedName("showSubfoldersAsItems") val showSubfoldersAsItems: Boolean? = null,
    @SerializedName("showHiddenFiles") val showHiddenFiles: Boolean? = null,
    @SerializedName("allFiles") val allFiles: Boolean? = null,
    @SerializedName("isDestination") val isDestination: Boolean? = null,
    @SerializedName("destinationColor") val destinationColor: Int? = null,
    @SerializedName("comment") val comment: String? = null,
    @SerializedName("accessPin") val accessPin: String? = null,
    @SerializedName("slideshowInterval") val slideshowInterval: Int? = null
) {
    /**
     * S1016: single source of the frozen contract write rule -
     * `writable = (readOnly == false) OR (isDestination == true)`; anything else is read-only.
     * A null/true [readOnly] with no destination resolves to read-only (back-compat default).
     */
    fun resolveReadOnly(): Boolean = !(readOnly == false || isDestination == true)
}

/**
 * Typed parse/validation failure so the UI can map reasons to distinct messages.
 *
 * [config] is set only for [Reason.PASSWORD_REQUIRED]: the config is valid, so the caller asks for the
 * password and re-runs the import with it instead of re-parsing.
 */
class CompanionConfigException(
    val reason: Reason,
    message: String,
    cause: Throwable? = null,
    val config: CompanionConfigDto? = null
) : Exception(message, cause) {
    enum class Reason {
        /**
         * The config carries no password (`""` - the exporter's "exclude password" choice) and nothing is
         * stored for its server; importing it would create a resource that cannot log in.
         */
        PASSWORD_REQUIRED,

        /** Payload is not JSON / not the FMSCFG1 wrapper / undecodable. */
        MALFORMED,

        /** schemaVersion is newer than this app understands - user must update the app. */
        UNSUPPORTED_VERSION,

        /** Structurally valid JSON but required fields are missing or invalid. */
        INVALID_CONTENT,

        /**
         * FMSCFG 2.7: the host-key fingerprint is absent or not in its canonical spelling, so the whole
         * file is refused. Its own reason because the refusal must name that field.
         */
        INVALID_FINGERPRINT,

        /**
         * FMSCFG 2.6 C3: no access path of a direct kind (`lan`, `ipv6`, `portforward`) - a tunnel path alone
         * or only unknown kinds. Its own reason because the contract asks for a "no usable access path" message.
         */
        NO_USABLE_ACCESS_PATH,

        /**
         * S4649, Q1=A: the share side refuses to export an SFTP resource whose server key was never pinned.
         * The S4643 importer refuses a blank-fingerprint config whole (C2), so exporting one would only hand
         * the recipient a file their app rejects - connect to the server once, then share.
         */
        UNPINNED_HOST_KEY
    }
}
