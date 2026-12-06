package com.sza.fastmediasorter.domain.remotecontrol.verbs

import android.content.Context
import android.net.Uri
import com.google.gson.JsonObject
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.playback.BackgroundPlaybackStarter
import com.sza.fastmediasorter.domain.remotecontrol.RemoteArgKind
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandAnswer
import com.sza.fastmediasorter.domain.remotecontrol.RemoteConfirm
import com.sza.fastmediasorter.domain.remotecontrol.RemoteRiskClass
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbArg
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbExit
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbHandler
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbSpec
import timber.log.Timber
import javax.inject.Inject

/**
 * `playback-start`: opens the given stream or file in this app and plays it. The URL is data the
 * app opens in itself, never code to run (REMOTE-CONTROL rule 6), so the verb stays `safe` and a
 * controller with the `safe` grant sends it without a person on the phone.
 */
class PlaybackStartRemoteVerb @Inject constructor(
    private val starter: BackgroundPlaybackStarter,
) : RemoteVerbHandler {
    override val spec: RemoteVerbSpec = SPEC

    override fun describe(context: Context, args: JsonObject): String =
        context.getString(R.string.remote_command_verb_playback_start, args.get(ARG_URL)?.asString.orEmpty())

    override suspend fun run(args: JsonObject): RemoteCommandAnswer {
        val url = args.get(ARG_URL)?.asString
        if (url.isNullOrEmpty()) return RemoteCommandAnswer.badArgument()
        val title = args.get(ARG_TITLE)?.asString
        val started = starter.start(Uri.parse(url), title)
        Timber.d("S5242: remote playback-start started=$started")
        return if (started) {
            RemoteCommandAnswer.done()
        } else {
            RemoteCommandAnswer(
                RemoteCommandAnswer.STATUS_FAILED,
                RemoteCommandAnswer.EXIT_FAILED,
                message = "Playback did not start on this phone.",
            )
        }
    }

    companion object {
        private const val ARG_URL = "url"
        private const val ARG_TITLE = "title"

        val SPEC = RemoteVerbSpec(
            name = "playback-start",
            summary = "Open the given stream or file in this app and play it.",
            riskClass = RemoteRiskClass.SAFE,
            confirm = RemoteConfirm.GRANT,
            args = listOf(
                RemoteVerbArg(
                    name = ARG_URL,
                    kind = RemoteArgKind.STRING,
                    description = "the stream or file to open and play",
                    required = true,
                ),
                RemoteVerbArg(
                    name = ARG_TITLE,
                    kind = RemoteArgKind.STRING,
                    description = "the title to show in the media notification",
                ),
            ),
            timeoutMs = BackgroundPlaybackStarter.START_TIMEOUT_MS,
            idempotent = false,
            exitCodes = listOf(
                RemoteVerbExit(RemoteCommandAnswer.EXIT_OK, "done"),
                RemoteVerbExit(RemoteCommandAnswer.EXIT_FAILED, "the audio did not start"),
            ),
        )
    }
}
