package com.sza.fastmediasorter.broadcast.remote

import android.content.Context
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.broadcast.BroadcastSourceController
import com.sza.fastmediasorter.broadcast.BroadcastState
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
import javax.inject.Inject

/** `broadcast list` (REMOTE-CONTROL 0.15 rule 29). */
class BroadcastListRemoteVerb @Inject constructor(
    private val controller: BroadcastSourceController,
) : RemoteVerbHandler {
    override val spec: RemoteVerbSpec = SPEC

    override fun describe(context: Context, args: JsonObject): String =
        context.getString(R.string.remote_command_verb_broadcast_list)

    override suspend fun run(args: JsonObject): RemoteCommandAnswer {
        val live = controller.state.value as? BroadcastState.Live
        val items = JsonArray()
        if (live != null) {
            items.add(
                JsonObject().apply {
                    addProperty("id", live.descriptor.sourceId ?: DEFAULT_LIVE_ID)
                    addProperty("title", live.descriptor.title.orEmpty())
                    addProperty("mode", live.descriptor.mode)
                    addProperty("listeners", controller.listenerCount.value)
                },
            )
        }
        return RemoteCommandAnswer.done(
            JsonObject().apply {
                addProperty("count", items.size())
                add("broadcasts", items)
            },
        )
    }

    companion object {
        private const val DEFAULT_LIVE_ID = "live"

        val SPEC = RemoteVerbSpec(
            name = "broadcast list",
            summary = "List active broadcasts running from this phone.",
            riskClass = RemoteRiskClass.SAFE,
            confirm = RemoteConfirm.GRANT,
            returns = listOf(
                RemoteVerbReturn("count", RemoteArgKind.INT, "number of active broadcasts"),
                RemoteVerbReturn("broadcasts", RemoteArgKind.STRING, "JSON array of active broadcasts"),
            ),
            since = RemoteVerbManifest.SINCE_EXCHANGE_VERBS,
        )
    }
}

/**
 * `broadcast stop` (REMOTE-CONTROL 0.15 rule 29): stops an active broadcast by optional `id`, alongside the
 * legacy `broadcast-stop` verb kept for older callers.
 */
class BroadcastStopByIdRemoteVerb @Inject constructor(
    private val controller: BroadcastSourceController,
) : RemoteVerbHandler {
    override val spec: RemoteVerbSpec = SPEC

    override fun describe(context: Context, args: JsonObject): String =
        context.getString(R.string.remote_command_verb_broadcast_stop_id)

    override suspend fun run(args: JsonObject): RemoteCommandAnswer {
        val id = args.get(ARG_ID)?.asString?.trim()?.takeIf { it.isNotEmpty() }
        val live = controller.state.value as? BroadcastState.Live
        val activeId = live?.descriptor?.sourceId ?: DEFAULT_LIVE_ID
        val matches = live != null && (id == null || id == activeId || id == DEFAULT_LIVE_ID)
        return when {
            live == null && id == null -> RemoteCommandAnswer.done(JsonObject().apply { addProperty("stopped", false) })
            !matches -> RemoteCommandAnswer.targetMissing()
            else -> {
                controller.stop()
                RemoteCommandAnswer.done(JsonObject().apply { addProperty("stopped", true) })
            }
        }
    }

    companion object {
        private const val ARG_ID = "id"
        private const val DEFAULT_LIVE_ID = "live"

        val SPEC = RemoteVerbSpec(
            name = "broadcast stop",
            summary = "Stop the live broadcast of this phone, optionally matching a broadcast id.",
            riskClass = RemoteRiskClass.SAFE,
            confirm = RemoteConfirm.GRANT,
            args = listOf(
                RemoteVerbArg(
                    name = ARG_ID,
                    kind = RemoteArgKind.STRING,
                    description = "broadcast id to stop; omit to stop the active broadcast",
                    required = false,
                ),
            ),
            returns = listOf(
                RemoteVerbReturn("stopped", RemoteArgKind.BOOL, "whether a live broadcast was stopped"),
            ),
            exitCodes = listOf(
                RemoteVerbExit(RemoteCommandAnswer.EXIT_OK, "done"),
                RemoteVerbExit(RemoteCommandAnswer.EXIT_NOT_READY, "no broadcast with that id is live"),
            ),
            since = RemoteVerbManifest.SINCE_EXCHANGE_VERBS,
        )
    }
}
