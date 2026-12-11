package com.sza.fastmediasorter.domain.remotecontrol.verbs

import android.content.Context
import com.google.gson.JsonObject
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.playback.BackgroundPlaybackTransport
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandAnswer
import com.sza.fastmediasorter.domain.remotecontrol.RemoteConfirm
import com.sza.fastmediasorter.domain.remotecontrol.RemoteRiskClass
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbHandler
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbSpec
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject

/**
 * `playback-play-pause`: toggles the audio that plays on this phone through the widget command
 * route; done also when nothing plays.
 */
class PlaybackPlayPauseRemoteVerb @Inject constructor(
    @ApplicationContext private val context: Context,
) : RemoteVerbHandler {
    override val spec: RemoteVerbSpec = SPEC

    override fun describe(context: Context, args: JsonObject): String =
        context.getString(R.string.remote_command_verb_playback_play_pause)

    override suspend fun run(args: JsonObject): RemoteCommandAnswer {
        BackgroundPlaybackTransport.playPause(context)
        return RemoteCommandAnswer.done()
    }

    companion object {
        val SPEC = RemoteVerbSpec(
            name = "playback-play-pause",
            summary = "Pause or resume the audio that plays on this phone; done also when nothing plays.",
            riskClass = RemoteRiskClass.SAFE,
            confirm = RemoteConfirm.GRANT,
        )
    }
}

/**
 * `playback-next`: skips to the next item of the playing list through the widget command route;
 * done also when nothing plays.
 */
class PlaybackNextRemoteVerb @Inject constructor(
    @ApplicationContext private val context: Context,
) : RemoteVerbHandler {
    override val spec: RemoteVerbSpec = SPEC

    override fun describe(context: Context, args: JsonObject): String =
        context.getString(R.string.remote_command_verb_playback_next)

    override suspend fun run(args: JsonObject): RemoteCommandAnswer {
        BackgroundPlaybackTransport.next(context)
        return RemoteCommandAnswer.done()
    }

    companion object {
        val SPEC = RemoteVerbSpec(
            name = "playback-next",
            summary = "Skip to the next item of the list playing on this phone; done also when nothing plays.",
            riskClass = RemoteRiskClass.SAFE,
            confirm = RemoteConfirm.GRANT,
        )
    }
}

/**
 * `playback-previous`: returns to the previous item of the playing list through the widget command
 * route; done also when nothing plays.
 */
class PlaybackPreviousRemoteVerb @Inject constructor(
    @ApplicationContext private val context: Context,
) : RemoteVerbHandler {
    override val spec: RemoteVerbSpec = SPEC

    override fun describe(context: Context, args: JsonObject): String =
        context.getString(R.string.remote_command_verb_playback_previous)

    override suspend fun run(args: JsonObject): RemoteCommandAnswer {
        BackgroundPlaybackTransport.previous(context)
        return RemoteCommandAnswer.done()
    }

    companion object {
        val SPEC = RemoteVerbSpec(
            name = "playback-previous",
            summary = "Return to the previous item of the list playing on this phone; done also when nothing plays.",
            riskClass = RemoteRiskClass.SAFE,
            confirm = RemoteConfirm.GRANT,
        )
    }
}
