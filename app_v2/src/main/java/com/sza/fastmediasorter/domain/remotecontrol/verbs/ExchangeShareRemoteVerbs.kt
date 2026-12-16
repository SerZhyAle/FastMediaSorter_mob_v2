package com.sza.fastmediasorter.domain.remotecontrol.verbs

import android.content.Context
import android.net.Uri
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.capability.CapabilityAvailability
import com.sza.fastmediasorter.core.capability.MediaCapabilities
import com.sza.fastmediasorter.data.repository.settings.ExchangeGrantRepository
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.model.SftpServerState
import com.sza.fastmediasorter.domain.remotecontrol.RemoteArgKind
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandAnswer
import com.sza.fastmediasorter.domain.remotecontrol.RemoteConfirm
import com.sza.fastmediasorter.domain.remotecontrol.RemoteRiskClass
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbArg
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbExit
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbHandler
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbManifest
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbReturn
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbSpec
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import com.sza.fastmediasorter.domain.repository.SftpServerRepository
import com.sza.fastmediasorter.domain.usecase.sftpserver.ManageExchangeGrantsUseCase
import com.sza.fastmediasorter.domain.usecase.sftpserver.ManageExchangeProducerUseCase
import com.sza.fastmediasorter.service.SftpServerService
import com.sza.fastmediasorter.utils.queryTreeDisplayName
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.first
import javax.inject.Inject

/** `resource list` (REMOTE-CONTROL 0.15 rule 29): non-hidden resources with no credentials or PINs. */
class ResourceListRemoteVerb @Inject constructor(
    private val resources: ResourceRepository,
) : RemoteVerbHandler {
    override val spec: RemoteVerbSpec = SPEC

    override fun describe(context: Context, args: JsonObject): String =
        context.getString(R.string.remote_command_verb_resource_list)

    override suspend fun run(args: JsonObject): RemoteCommandAnswer {
        val visible = resources.getAllResourcesSync()
            .filterNot { it.isHidden }
            .take(MAX_RESOURCES)
        val items = JsonArray().apply {
            visible.forEach { resource ->
                add(
                    JsonObject().apply {
                        addProperty("id", resource.id)
                        addProperty("name", resource.name)
                        addProperty("type", resource.type.name)
                        addProperty("readOnly", resource.isReadOnly)
                        addProperty("destination", resource.isDestination)
                        addProperty("fileCount", resource.fileCount)
                    },
                )
            }
        }
        return RemoteCommandAnswer.done(
            JsonObject().apply {
                addProperty("count", visible.size)
                add("resources", items)
            },
        )
    }

    companion object {
        private const val MAX_RESOURCES = 200

        val SPEC = RemoteVerbSpec(
            name = "resource list",
            summary = "List the folders and network sources configured in this app.",
            riskClass = RemoteRiskClass.READS_USER_DATA,
            confirm = RemoteConfirm.GRANT,
            returns = listOf(
                RemoteVerbReturn("count", RemoteArgKind.INT, "number of listed resources"),
                RemoteVerbReturn("resources", RemoteArgKind.STRING, "JSON array of resources"),
            ),
            since = RemoteVerbManifest.SINCE_EXCHANGE_VERBS,
        )
    }
}

/** `share list` (REMOTE-CONTROL 0.15 rule 29): shared folders and guest names, never secrets or codes. */
class ShareListRemoteVerb @Inject constructor(
    @ApplicationContext private val context: Context,
    private val sftpServer: SftpServerRepository,
    private val grants: ExchangeGrantRepository,
    private val capabilityAvailability: CapabilityAvailability,
    private val mediaCapabilities: MediaCapabilities,
) : RemoteVerbHandler {
    override val spec: RemoteVerbSpec = SPEC

    override fun available(): Boolean = capabilityAvailability.isSftpServerAvailable(mediaCapabilities)

    override fun describe(context: Context, args: JsonObject): String =
        context.getString(R.string.remote_command_verb_share_list)

    override suspend fun run(args: JsonObject): RemoteCommandAnswer {
        val config = sftpServer.config.first()
        val exchange = sftpServer.exchangeConfig.first()
        val allGrants = grants.snapshot()
        val items = JsonArray().apply {
            config.rootUris.forEach { uri ->
                val guests = allGrants.filter { it.rootUri == uri }.mapNotNull { it.guest }
                val name = resolveRootLabel(context, uri)
                add(
                    JsonObject().apply {
                        addProperty("name", name)
                        addProperty("uri", uri)
                        add("guests", JsonArray().apply { guests.forEach(::add) })
                    },
                )
            }
        }
        return RemoteCommandAnswer.done(
            JsonObject().apply {
                addProperty("running", sftpServer.state.value is SftpServerState.Running)
                addProperty("publishing", exchange.enabled)
                addProperty("count", config.rootUris.size)
                add("shares", items)
            },
        )
    }

    companion object {
        val SPEC = RemoteVerbSpec(
            name = "share list",
            summary = "List the shared folders of this device and whether sharing is active.",
            riskClass = RemoteRiskClass.READS_USER_DATA,
            confirm = RemoteConfirm.GRANT,
            returns = listOf(
                RemoteVerbReturn("running", RemoteArgKind.BOOL, "whether the share server is running"),
                RemoteVerbReturn("publishing", RemoteArgKind.BOOL, "whether sharing through the exchange is on"),
                RemoteVerbReturn("count", RemoteArgKind.INT, "number of shared folders"),
                RemoteVerbReturn("shares", RemoteArgKind.STRING, "JSON array of shared folders"),
            ),
            since = RemoteVerbManifest.SINCE_EXCHANGE_VERBS,
        )
    }
}

/** `share add` (REMOTE-CONTROL 0.15 rule 29): adds a folder to the share and starts exchange sharing. */
@Suppress("LongParameterList")
class ShareAddRemoteVerb @Inject constructor(
    @ApplicationContext private val context: Context,
    private val sftpServer: SftpServerRepository,
    private val resources: ResourceRepository,
    private val producer: ManageExchangeProducerUseCase,
    private val grants: ManageExchangeGrantsUseCase,
    private val capabilityAvailability: CapabilityAvailability,
    private val mediaCapabilities: MediaCapabilities,
) : RemoteVerbHandler {
    override val spec: RemoteVerbSpec = SPEC

    override fun available(): Boolean = capabilityAvailability.isSftpServerAvailable(mediaCapabilities)

    override fun describe(context: Context, args: JsonObject): String {
        val folder = args.get(ARG_FOLDER)?.asString.orEmpty()
        val target = args.get(ARG_FOR)?.asString?.takeIf { it.isNotBlank() }
        return if (target != null) {
            context.getString(R.string.remote_command_verb_share_add_for, folder, target)
        } else {
            context.getString(R.string.remote_command_verb_share_add_folder, folder)
        }
    }

    override suspend fun run(args: JsonObject): RemoteCommandAnswer {
        val query = args.get(ARG_FOLDER)?.asString?.trim().orEmpty()
        val guest = args.get(ARG_FOR)?.asString?.trim()?.takeIf { it.isNotEmpty() }
        val invalidGuest = guest != null && !DeviceExchangeAccountEntry.isValidLogin(guest)
        val resolved = if (query.isNotEmpty() && !invalidGuest) resolveShareTarget(query) else null
        return when {
            query.isEmpty() || invalidGuest -> RemoteCommandAnswer.badArgument()
            resolved == null -> RemoteCommandAnswer.targetMissing()
            else -> applyShare(resolved, guest)
        }
    }

    private suspend fun applyShare(resolved: ResolvedShareRoot, guest: String?): RemoteCommandAnswer {
        sftpServer.addRoot(resolved.uri)
        sftpServer.setEnabled(true)
        SftpServerService.start(context)
        producer.startPublishing()
        return if (guest != null && grants.grantGuest(resolved.uri, resolved.name, guest) == null) {
            RemoteCommandAnswer(
                RemoteCommandAnswer.STATUS_FAILED,
                RemoteCommandAnswer.EXIT_FAILED,
                message = "The guest grant could not be stored on this device.",
            )
        } else {
            RemoteCommandAnswer.done(
                JsonObject().apply {
                    addProperty("name", resolved.name)
                    addProperty("uri", resolved.uri)
                    guest?.let { addProperty("grantedTo", it) }
                },
            )
        }
    }

    private suspend fun resolveShareTarget(query: String): ResolvedShareRoot? {
        val configured = sftpServer.config.first().rootUris
        val fromConfigured = configured
            .firstOrNull { matchesQuery(it, resolveRootLabel(context, it), query) }
            ?.let { uri -> ResolvedShareRoot(uri, resolveRootLabel(context, uri)) }
        if (fromConfigured != null) return fromConfigured
        val resourceId = query.toLongOrNull()
        val fromResource = resources.getAllResourcesSync()
            .filter { it.type == ResourceType.LOCAL && it.path.startsWith(CONTENT_URI_PREFIX) }
            .firstOrNull { res ->
                (resourceId != null && res.id == resourceId) ||
                    res.path == query ||
                    res.name.equals(query, ignoreCase = true)
            }
            ?.let { res -> ResolvedShareRoot(res.path, res.name) }
        return fromResource ?: resolvePersistedRoot(query)
    }

    private suspend fun resolvePersistedRoot(query: String): ResolvedShareRoot? {
        val persisted = context.contentResolver.persistedUriPermissions
            .filter { it.isReadPermission }
            .map { it.uri.toString() }
        return persisted
            .firstOrNull { uri -> matchesQuery(uri, resolveRootLabel(context, uri), query) }
            ?.let { uri -> ResolvedShareRoot(uri, resolveRootLabel(context, uri)) }
    }

    private data class ResolvedShareRoot(val uri: String, val name: String)

    companion object {
        private const val ARG_FOLDER = "folder"
        private const val ARG_FOR = "for"
        private const val CONTENT_URI_PREFIX = "content://"

        val SPEC = RemoteVerbSpec(
            name = "share add",
            summary = "Share a folder from this device after the person on the device confirms it.",
            riskClass = RemoteRiskClass.LEAVES_MACHINE,
            confirm = RemoteConfirm.DEVICE,
            args = listOf(
                RemoteVerbArg(
                    name = ARG_FOLDER,
                    kind = RemoteArgKind.STRING,
                    description = "name, id or persisted URI of a local folder to share",
                    required = true,
                ),
                RemoteVerbArg(
                    name = ARG_FOR,
                    kind = RemoteArgKind.STRING,
                    description = "optional guest login on the exchange server to grant access to",
                    required = false,
                ),
            ),
            returns = listOf(
                RemoteVerbReturn("name", RemoteArgKind.STRING, "display name of the shared folder"),
                RemoteVerbReturn("uri", RemoteArgKind.STRING, "persisted tree URI of the share"),
            ),
            idempotent = false,
            exitCodes = listOf(
                RemoteVerbExit(RemoteCommandAnswer.EXIT_OK, "the folder is shared"),
                RemoteVerbExit(RemoteCommandAnswer.EXIT_NOT_READY, "no matching folder was found"),
                RemoteVerbExit(RemoteCommandAnswer.EXIT_FAILED, "the guest grant could not be saved"),
            ),
            since = RemoteVerbManifest.SINCE_EXCHANGE_VERBS,
        )
    }
}

/** `share remove` (REMOTE-CONTROL 0.15 rule 29): revokes bound grants and removes a shared folder. */
class ShareRemoveRemoteVerb @Inject constructor(
    @ApplicationContext private val context: Context,
    private val sftpServer: SftpServerRepository,
    private val grantRepository: ExchangeGrantRepository,
    private val grants: ManageExchangeGrantsUseCase,
    private val capabilityAvailability: CapabilityAvailability,
    private val mediaCapabilities: MediaCapabilities,
) : RemoteVerbHandler {
    override val spec: RemoteVerbSpec = SPEC

    override fun available(): Boolean = capabilityAvailability.isSftpServerAvailable(mediaCapabilities)

    override fun describe(context: Context, args: JsonObject): String {
        val name = args.get(ARG_NAME)?.asString.orEmpty()
        return context.getString(R.string.remote_command_verb_share_remove_name, name)
    }

    override suspend fun run(args: JsonObject): RemoteCommandAnswer {
        val query = args.get(ARG_NAME)?.asString?.trim().orEmpty()
        val roots = if (query.isNotEmpty()) sftpServer.config.first().rootUris else emptyList()
        val matched = if (query.isNotEmpty()) {
            roots.firstOrNull { matchesQuery(it, resolveRootLabel(context, it), query) }
        } else {
            null
        }
        return when {
            query.isEmpty() -> RemoteCommandAnswer.badArgument()
            matched == null -> RemoteCommandAnswer.targetMissing()
            else -> removeMatchedRoot(matched)
        }
    }

    private suspend fun removeMatchedRoot(matched: String): RemoteCommandAnswer {
        grantRepository.snapshot()
            .filter { it.rootUri == matched }
            .forEach { grants.revoke(it.grantId) }
        sftpServer.removeRoot(matched)
        return RemoteCommandAnswer.done(
            JsonObject().apply {
                addProperty("removed", resolveRootLabel(context, matched))
                addProperty("uri", matched)
            },
        )
    }

    companion object {
        private const val ARG_NAME = "name"

        val SPEC = RemoteVerbSpec(
            name = "share remove",
            summary = "Stop sharing a folder after the person on the device confirms it.",
            riskClass = RemoteRiskClass.LEAVES_MACHINE,
            confirm = RemoteConfirm.DEVICE,
            args = listOf(
                RemoteVerbArg(
                    name = ARG_NAME,
                    kind = RemoteArgKind.STRING,
                    description = "name or URI of the shared folder to remove",
                    required = true,
                ),
            ),
            returns = listOf(
                RemoteVerbReturn("removed", RemoteArgKind.STRING, "name of the removed share"),
            ),
            idempotent = false,
            exitCodes = listOf(
                RemoteVerbExit(RemoteCommandAnswer.EXIT_OK, "the share was removed"),
                RemoteVerbExit(RemoteCommandAnswer.EXIT_NOT_READY, "no matching share was found"),
            ),
            since = RemoteVerbManifest.SINCE_EXCHANGE_VERBS,
        )
    }
}

private suspend fun resolveRootLabel(context: Context, uri: String): String =
    context.queryTreeDisplayName(Uri.parse(uri)) ?: Uri.parse(uri).lastPathSegment ?: uri

private fun matchesQuery(uri: String, label: String, query: String): Boolean {
    val segment = Uri.parse(uri).lastPathSegment.orEmpty()
    return uri == query || label.equals(query, ignoreCase = true) || segment.equals(query, ignoreCase = true)
}
