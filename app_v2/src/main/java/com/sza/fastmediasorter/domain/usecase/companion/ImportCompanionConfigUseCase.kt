package com.sza.fastmediasorter.domain.usecase.companion

import android.content.Context
import android.net.Uri
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.companion.CompanionAccessPathDto
import com.sza.fastmediasorter.data.companion.CompanionConfigDto
import com.sza.fastmediasorter.data.companion.CompanionConfigException
import com.sza.fastmediasorter.data.companion.CompanionConfigParser
import com.sza.fastmediasorter.data.companion.CompanionResourceTokens
import com.sza.fastmediasorter.data.companion.CompanionRootDto
import com.sza.fastmediasorter.domain.model.HostPort
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.ResourceProfile
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.model.SftpShareId
import com.sza.fastmediasorter.domain.model.SftpTunnelAddress
import com.sza.fastmediasorter.domain.model.SftpTunnelAddress.forLog
import com.sza.fastmediasorter.domain.model.mediaPreset
import com.sza.fastmediasorter.domain.repository.NetworkCredentialsRepository
import com.sza.fastmediasorter.domain.usecase.AddResourceUseCase
import com.sza.fastmediasorter.domain.usecase.SmbOperationsUseCase
import com.sza.fastmediasorter.utils.SftpPathUtils
import com.sza.fastmediasorter.utils.SshFingerprintNormalizer
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject

/**
 * Outcome summary for the UI toast.
 *
 * [resourceNames] lists every resource named in the config (used by the external attachment dialog,
 * unchanged by S1012). [addedNames]/[updatedNames] carry the in-app add-or-update split so the
 * coordinator can render counts and name the single-affected case; both are empty on the insert-only
 * path (external attachment) where every resource is counted as added via [resourceNames].
 */
data class CompanionImportResult(
    val resourceNames: List<String>,
    val host: String,
    val port: Int,
    val addedNames: List<String> = emptyList(),
    val updatedNames: List<String> = emptyList(),
    val createdResourceIds: List<Long> = emptyList()
)

/**
 * S0421: one-action import of a Windows-companion `.fmscfg` config.
 *
 * Maps the parsed [CompanionConfigDto] onto the existing SFTP stack:
 * - credential -> [SmbOperationsUseCase.saveSftpCredentials] (existing encrypted store);
 * - host key -> [MediaResource.hostKeyFingerprint] (S0046 TOFU pinning - no new pinning impl);
 * - one read-only SFTP resource per shared root, path built by [SftpPathUtils].
 *
 * Access path selection: the list is contract-ordered LAN first, then IPv6, then port-forward;
 * the primary path is the FIRST path of one of those direct kinds because [MediaResource] stores a
 * single path, and the other usable paths travel as [MediaResource.altAccessPaths] (S1006). A config
 * without a direct path is refused whole as [CompanionConfigException.Reason.NO_USABLE_ACCESS_PATH] (FMSCFG 2.6
 * C3); one without a fingerprint, or with a fingerprint that is not `SHA256:<base64>`, as
 * [CompanionConfigException.Reason.INVALID_FINGERPRINT] (C2).
 */
class ImportCompanionConfigUseCase @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val parser: CompanionConfigParser,
    private val smbOperationsUseCase: SmbOperationsUseCase,
    private val addResourceUseCase: AddResourceUseCase,
    private val credentialsRepository: NetworkCredentialsRepository,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher
) {

    /** Reads and imports a `.fmscfg` document picked via SAF. */
    // The broad catch is an intentional import-boundary guard: any stream/IO/security/parse failure
    // must surface as Result.failure, not crash the picker. (S0988: surfaced by the diff-scoped gate.)
    @Suppress("TooGenericExceptionCaught")
    suspend operator fun invoke(uri: Uri): Result<CompanionImportResult> = withContext(ioDispatcher) {
        try {
            val bytes = context.contentResolver.openInputStream(uri)?.use { stream ->
                stream.readBytes()
            } ?: return@withContext Result.failure(
                CompanionConfigException(CompanionConfigException.Reason.MALFORMED, "Cannot open $uri")
            )
            if (bytes.size > MAX_CONFIG_BYTES) {
                return@withContext Result.failure(
                    CompanionConfigException(
                        CompanionConfigException.Reason.MALFORMED,
                        "Config file too large: ${bytes.size} bytes"
                    )
                )
            }
            // S1012: in-app file import add-or-updates matching resources (no duplicates on re-import).
            import(parser.parse(bytes), matchExistingByPath = true)
        } catch (e: CompanionConfigException) {
            Timber.w(e, "Companion config rejected: ${e.reason}")
            Result.failure(e)
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "Companion config import failed")
            Result.failure(e)
        }
    }

    /**
     * S0988: imports a raw payload string decoded from a companion QR. Same parser/validation as the
     * file path - the QR carries the identical schemaVersion-1 JSON (plain or `FMSCFG1:` compressed).
     */
    suspend fun importFromPayload(payload: String): Result<CompanionImportResult> = withContext(ioDispatcher) {
        // parse() throws only CompanionConfigException (it wraps JSON/base64/gzip failures itself);
        // import() returns a Result and never throws - so a typed catch is all that is needed here.
        val dto = try {
            parser.parse(payload)
        } catch (e: CompanionConfigException) {
            Timber.w(e, "Companion QR rejected: ${e.reason}")
            return@withContext Result.failure(e)
        }
        // S1012: in-app QR import add-or-updates matching resources (no duplicates on re-import).
        import(dto, matchExistingByPath = true)
    }

    /**
     * FMSCFG 2.6 C2 / 2.7: whether the file carries a fingerprint this import accepts. Public so a screen can
     * refuse before it asks the person to confirm an import that would be rejected anyway.
     */
    fun hasAcceptableFingerprint(config: CompanionConfigDto): Boolean {
        val supplied = config.hostKeyFingerprintSha256 ?: return false
        return SshFingerprintNormalizer.canonical(supplied) == supplied
    }

    /**
     * Imports an already-parsed config (QR payload path reuses this directly).
     *
     * S1012: [matchExistingByPath] enables the companion add-or-update path (in-app QR/file entries).
     * The external attachment activity calls this with the default (false), keeping its insert-only
     * behaviour and result dialog unchanged.
     */
    suspend fun import(
        config: CompanionConfigDto,
        matchExistingByPath: Boolean = false
    ): Result<CompanionImportResult> = withContext(ioDispatcher) {
        // FMSCFG 2.6 C3: the primary is the first path of a direct kind, never merely the first path -
        // a tunnel-only or unknown-kind-only file would otherwise create a resource that dials the
        // exchange server as SSH. No direct path refuses the whole document, nothing is written.
        val allAccessPaths = config.accessPaths.orEmpty()
        val accessPath = allAccessPaths.firstOrNull { it.isDirectEndpoint() }
            ?: return@withContext refuse(
                CompanionConfigException.Reason.NO_USABLE_ACCESS_PATH,
                "No usable access path: no lan, ipv6 or portforward path in the config"
            )
        val host = requireNotNull(accessPath.host) { "checked by isDirectEndpoint" }
        val port = requireNotNull(accessPath.port) { "checked by isDirectEndpoint" }
        // S1006: every other access path becomes a reachable-endpoint fallback candidate,
        // so one imported resource works on the home LAN and remotely (SftpEndpointResolver picks the live one).
        val altEndpoints = allAccessPaths.filterNot { it === accessPath }
            .mapNotNull(::toAlternateEndpoint)
            .filterNot { it.host == host && it.port == port }
            .distinct()

        // FMSCFG 2.6 C2: an absent or blank fingerprint means not pinned, and an import that connects to an
        // unpinned server without the person accepting the presented key is refused; so is any value that is
        // not exactly `SHA256:<base64-no-padding>` (the normalizer also accepts bare base64, hex and padded
        // forms for manual entry, which the file format does not allow). Whole file refused, no partial import.
        val canonicalFingerprint: String = config.hostKeyFingerprintSha256
            ?.takeIf { hasAcceptableFingerprint(config) }
            ?: return@withContext refuse(
                CompanionConfigException.Reason.INVALID_FINGERPRINT,
                "Host-key fingerprint is absent or not in SHA256:<base64> form"
            )

        // An empty password is the exporter's "exclude password" choice. Without a secret already stored
        // for this server the import would create resources that cannot log in, so the caller must ask.
        if (config.password.isNullOrBlank() && !hasStoredSecret(host, port)) {
            return@withContext Result.failure(
                CompanionConfigException(
                    CompanionConfigException.Reason.PASSWORD_REQUIRED,
                    "Config carries no password and none is stored for $host:$port",
                    config = config
                )
            )
        }

        val primaryEndpoint = HostPort(host, port)
        val credentialsId = saveCredentials(config, primaryEndpoint, altEndpoints).getOrElse { e ->
            return@withContext Result.failure(e)
        }
        val resources = config.roots.orEmpty().map { root ->
            buildResource(
                root = root,
                primary = primaryEndpoint,
                credentialsId = credentialsId,
                canonicalFingerprint = canonicalFingerprint,
                configName = config.resourceName?.ifBlank { null },
                altEndpoints = altEndpoints,
                configAccessNote = config.accessNote
            )
        }

        addResourceUseCase.addMultiple(resources, matchExistingByPath = matchExistingByPath).fold(
            onSuccess = { addResult ->
                Timber.i(
                    "Companion import for ${forLog(host)}:$port: added ${addResult.addedCount}, " +
                        "updated ${addResult.updatedCount}"
                )
                Result.success(
                    CompanionImportResult(
                        resourceNames = resources.map { it.name },
                        host = host,
                        port = port,
                        addedNames = addResult.addedNames,
                        updatedNames = addResult.updatedNames,
                        createdResourceIds = addResult.createdResourceIds
                    )
                )
            },
            onFailure = { e ->
                Timber.e(e, "Companion import: resource add failed")
                Result.failure(e)
            }
        )
    }

    /** FMSCFG 2.6 C3: a path of a kind that is an SSH endpoint of the share itself, with a dialable host and port. */
    private fun CompanionAccessPathDto.isDirectEndpoint(): Boolean =
        kind in DIRECT_KINDS && !host.isNullOrBlank() && port != null

    private fun toAlternateEndpoint(ap: CompanionAccessPathDto): HostPort? {
        val altHost = ap.host
        val altPort = ap.port
        return when {
            altHost.isNullOrBlank() || altPort == null -> null
            // ANYWHERE-ACCESS 4.2: the tunnel path names the exchange server, never an SSH endpoint,
            // so it travels as a tunnel address or, without a usable share id, not at all.
            ap.kind == CompanionAccessPathDto.KIND_RENDEZVOUS_TUNNEL ->
                ap.shareId
                    ?.takeIf(SftpShareId::isValid)
                    ?.let { HostPort(SftpTunnelAddress.host(it, altHost), altPort) }
            ap.isDirectEndpoint() -> HostPort(altHost, altPort)
            // FMSCFG: a parser ignores a path of a kind it does not know and never dials it as SSH.
            else -> null
        }
    }

    // The detail names the rule only, never a host, fingerprint or credential (the payload is a secret).
    private fun refuse(reason: CompanionConfigException.Reason, detail: String): Result<CompanionImportResult> {
        Timber.w("Companion import refused: %s", detail)
        return Result.failure(CompanionConfigException(reason, detail))
    }

    /**
     * S1002: maps one shared root onto a [MediaResource], applying the v2 resource params when present
     * and falling back to the frozen v1 defaults (ALL media types, scan subdirectories, read-only,
     * "Companion: <name>" comment) for every field a v1 config omits.
     *
     * Media-type precedence: explicit [CompanionRootDto.mediaTypes] > profile preset > v1 default.
     * S1016: read-only is the [CompanionRootDto.resolveReadOnly] policy - a root is writable when it
     * carries `readOnly:false` or is a destination; absent `readOnly` stays read-only (back-compat).
     * Destination color for actual destination slots is reassigned by [AddResourceUseCase.addMultiple].
     */
    private fun buildResource(
        root: CompanionRootDto,
        primary: HostPort,
        credentialsId: String,
        canonicalFingerprint: String,
        configName: String?,
        altEndpoints: List<HostPort>,
        configAccessNote: String?
    ): MediaResource {
        val virtualPath = root.virtualPath.orEmpty()
        // A "/" root (the whole share) has no last segment to name it after.
        val label = root.label?.ifBlank { null } ?: virtualPath.trimStart('/').ifBlank { configName ?: primary.host }

        val profile = CompanionResourceTokens.profileFromToken(root.profile)
        val preset = profile?.mediaPreset()
        val explicitTypes = root.mediaTypes
            ?.mapNotNull { CompanionResourceTokens.mediaTypeFromToken(it) }
            ?.toSet()
            ?.ifEmpty { null }
        val mediaTypes = explicitTypes ?: preset?.supportedMediaTypes ?: DEFAULT_MEDIA_TYPES
        val isDestination = root.isDestination ?: false

        val base = MediaResource(
            id = 0,
            name = label,
            path = SftpPathUtils.buildSftpPath(host = primary.host, path = virtualPath, port = primary.port),
            type = ResourceType.SFTP,
            credentialsId = credentialsId,
            supportedMediaTypes = mediaTypes,
            allFiles = root.allFiles ?: preset?.allFiles ?: false,
            // Companion shares are whole folder trees; v1 default scans subdirectories.
            scanSubdirectories = root.scanSubdirectories ?: true,
            showSubfoldersAsItems = root.showSubfoldersAsItems ?: false,
            showHiddenFiles = root.showHiddenFiles ?: false,
            // S1016: read-only policy per the frozen contract rule (readOnly==false OR isDestination
            // == writable); absent readOnly stays read-only. Physical write capability is probed
            // separately into MediaResource.isWritable, so only the policy flag is set here.
            isReadOnly = root.resolveReadOnly(),
            isDestination = isDestination,
            comment = root.comment?.ifBlank { null } ?: configName?.let { "Companion: $it" },
            accessPin = root.accessPin?.ifBlank { null },
            profile = profile ?: ResourceProfile.NONE,
            rememberFileList = preset?.rememberFileList ?: false,
            hostKeyFingerprint = canonicalFingerprint,
            altAccessPaths = altEndpoints, // S1006: reachable-endpoint fallback candidates
            accessNote = configAccessNote // S1014: companion connectivity guidance shown on connect failure
        )
        // Only override the model defaults (interval 10, green color) when the config actually carries them.
        val withInterval = root.slideshowInterval?.takeIf { it > 0 }
            ?.let { base.copy(slideshowInterval = it) } ?: base
        return root.destinationColor?.let { withInterval.copy(destinationColor = it) } ?: withInterval
    }

    /** Saves the primary credential row and returns its id; a failed fallback row is logged, not fatal. */
    private suspend fun saveCredentials(
        config: CompanionConfigDto,
        primary: HostPort,
        altEndpoints: List<HostPort>
    ): Result<String> {
        val username = config.username.orEmpty()
        val password = config.password.orEmpty()
        val credentialsResult = smbOperationsUseCase.saveSftpCredentials(
            host = primary.host,
            port = primary.port,
            username = username,
            password = password
        )
        credentialsResult.onFailure { e ->
            Timber.e(e, "Companion import: credential save failed")
            return credentialsResult
        }

        // S1006: credentials are looked up by host:port at connect time, so each fallback candidate
        // needs its own row (same username/password - the companion uses one credential for all paths).
        altEndpoints.forEach { endpoint ->
            smbOperationsUseCase.saveSftpCredentials(
                host = endpoint.host,
                port = endpoint.port,
                username = username,
                password = password
            ).onFailure { e ->
                Timber.w(
                    e,
                    "Companion import: alt credential save failed for %s:%d",
                    forLog(endpoint.host),
                    endpoint.port
                )
            }
        }
        return credentialsResult
    }

    /** A stored password, or an SSH key that wins at connect time, makes an empty config password harmless. */
    private suspend fun hasStoredSecret(host: String, port: Int): Boolean {
        val stored = credentialsRepository.getByTypeServerAndPort(CREDENTIAL_TYPE_SFTP, host, port) ?: return false
        return stored.encryptedPassword.isNotEmpty() || stored.sshPrivateKey != null
    }

    companion object {
        private const val CREDENTIAL_TYPE_SFTP = "SFTP"
        private const val MAX_CONFIG_BYTES = 64 * 1024

        // CompanionAccessPathDto names only lan and portforward; ipv6 is the third direct kind of FMSCFG 2.x.
        private const val KIND_IPV6 = "ipv6"
        private val DIRECT_KINDS = setOf(
            CompanionAccessPathDto.KIND_LAN,
            KIND_IPV6,
            CompanionAccessPathDto.KIND_PORT_FORWARD
        )
        private val DEFAULT_MEDIA_TYPES = setOf(MediaType.IMAGE, MediaType.VIDEO, MediaType.AUDIO, MediaType.GIF)
    }
}
