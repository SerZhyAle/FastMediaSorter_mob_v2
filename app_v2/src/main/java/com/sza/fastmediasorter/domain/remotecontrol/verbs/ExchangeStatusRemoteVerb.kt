package com.sza.fastmediasorter.domain.remotecontrol.verbs

import android.content.Context
import com.google.gson.JsonObject
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.broadcast.BroadcastSourceController
import com.sza.fastmediasorter.broadcast.BroadcastState
import com.sza.fastmediasorter.data.remote.exchange.ExchangeReceiverControlStreams
import com.sza.fastmediasorter.data.remote.sftp.anywhere.SftpServerTunnelManager
import com.sza.fastmediasorter.data.repository.DeviceExchangeAccountRepository
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.SftpServerState
import com.sza.fastmediasorter.domain.remotecontrol.RemoteArgKind
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandAnswer
import com.sza.fastmediasorter.domain.remotecontrol.RemoteConfirm
import com.sza.fastmediasorter.domain.remotecontrol.RemoteControlRepository
import com.sza.fastmediasorter.domain.remotecontrol.RemoteRiskClass
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbHandler
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbManifest
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbReturn
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbSpec
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.repository.SftpServerRepository
import kotlinx.coroutines.flow.first
import java.time.Instant
import javax.inject.Inject

/**
 * Base verb of REMOTE-CONTROL 0.15 rules 6 and 29: tells whether this device is connected to an exchange server,
 * to which server, since when, and which exchange functions are currently active.
 */
@Suppress("LongParameterList")
class ExchangeStatusRemoteVerb @Inject constructor(
    private val accounts: DeviceExchangeAccountRepository,
    private val tunnel: SftpServerTunnelManager,
    private val receivers: ExchangeReceiverControlStreams,
    private val remoteControl: RemoteControlRepository,
    private val sftpServer: SftpServerRepository,
    private val broadcastSource: BroadcastSourceController,
    private val settings: SettingsRepository,
) : RemoteVerbHandler {
    override val spec: RemoteVerbSpec = SPEC

    override fun describe(context: Context, args: JsonObject): String =
        context.getString(R.string.remote_command_verb_exchange_status)

    override suspend fun run(args: JsonObject): RemoteCommandAnswer {
        val entries = accounts.entries.first()
        val tunnelEntry = tunnel.liveEntry
        val tunnelSince = tunnel.liveConnectedSinceMillis
        val receiverLive = if (tunnelEntry == null) receivers.liveConnection() else null
        val liveEntry = tunnelEntry ?: receiverLive?.first
        val liveSince = if (tunnelEntry != null) tunnelSince else receiverLive?.second
        val connected = liveEntry != null && liveSince != null
        val fallbackEntry = entries.firstOrNull { it.outgoing } ?: entries.firstOrNull()
        val server = (liveEntry ?: fallbackEntry)?.let { formatHostPort(it.host, it.port) }.orEmpty()
        val since = liveSince?.takeIf { connected }?.let { Instant.ofEpochMilli(it).toString() }.orEmpty()
        val functions = activeFunctions(entries)
        return RemoteCommandAnswer.done(
            JsonObject().apply {
                addProperty("connected", connected)
                addProperty("server", server)
                addProperty("since", since)
                addProperty("functions", functions.joinToString(","))
            },
        )
    }

    private suspend fun activeFunctions(entries: List<DeviceExchangeAccountEntry>): List<String> {
        val appSettings = settings.getSettings().first()
        val sharePublishing = sftpServer.state.value is SftpServerState.Running &&
            sftpServer.exchangeConfig.first().enabled
        return listOfNotNull(
            // Rule 32 (P9): the rule 8 switch reads as on while in personal mode.
            "commands".takeIf { remoteControl.listening.first() || remoteControl.isPersonalMode() },
            "share".takeIf { sharePublishing },
            "broadcast".takeIf { broadcastSource.state.value is BroadcastState.Live },
            "clipboard".takeIf { entries.any { it.takesPartInClipboard } },
            "notes".takeIf { entries.any { it.syncNotes } },
            "schedules".takeIf { appSettings.enableScheduledOperations && !appSettings.scheduledOperationsPaused },
        )
    }

    companion object {
        internal fun formatHostPort(host: String, port: Int): String {
            val trimmed = host.trim()
            if (trimmed.isEmpty()) return ""
            val formattedHost = if (trimmed.contains(':') && !trimmed.startsWith('[')) {
                "[$trimmed]"
            } else {
                trimmed
            }
            return "$formattedHost:$port"
        }

        val SPEC = RemoteVerbSpec(
            name = "exchange status",
            summary = "Tell whether this device is connected to an exchange server and which functions are active.",
            riskClass = RemoteRiskClass.SAFE,
            confirm = RemoteConfirm.GRANT,
            returns = listOf(
                RemoteVerbReturn("connected", RemoteArgKind.BOOL, "whether a live control stream is welcomed"),
                RemoteVerbReturn("server", RemoteArgKind.STRING, "the host and port of the exchange server"),
                RemoteVerbReturn("since", RemoteArgKind.STRING, "UTC timestamp when the session started"),
                RemoteVerbReturn("functions", RemoteArgKind.STRING, "active exchange functions on this device"),
            ),
            coldStart = RemoteVerbSpec.COLD_START_ONESHOT,
            since = RemoteVerbManifest.SINCE_EXCHANGE_VERBS,
        )
    }
}
