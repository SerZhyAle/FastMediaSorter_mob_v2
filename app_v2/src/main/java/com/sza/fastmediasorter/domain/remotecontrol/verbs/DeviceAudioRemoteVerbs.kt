package com.sza.fastmediasorter.domain.remotecontrol.verbs

import android.content.Context
import android.media.AudioManager
import android.view.KeyEvent
import com.google.gson.JsonObject
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.remotecontrol.RemoteArgKind
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandAnswer
import com.sza.fastmediasorter.domain.remotecontrol.RemoteConfirm
import com.sza.fastmediasorter.domain.remotecontrol.RemoteRiskClass
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbArg
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbHandler
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbSpec
import dagger.hilt.android.qualifiers.ApplicationContext
import timber.log.Timber
import javax.inject.Inject
import kotlin.math.roundToInt

/** The rule-19 stream names and the `AudioManager` streams they name; `master` is Android's media stream. */
private val STREAMS: Map<String, Int> = mapOf(
    "media" to AudioManager.STREAM_MUSIC,
    "ring" to AudioManager.STREAM_RING,
    "alarm" to AudioManager.STREAM_ALARM,
    "master" to AudioManager.STREAM_MUSIC,
)

/** `device volume-get` of REMOTE-CONTROL rule 19: the stream volumes of this device, one stream or all. */
class DeviceVolumeGetRemoteVerb @Inject constructor(
    @ApplicationContext private val context: Context,
) : RemoteVerbHandler {
    override val spec: RemoteVerbSpec = SPEC

    override fun describe(context: Context, args: JsonObject): String =
        context.getString(R.string.remote_command_verb_device_volume_get)

    override suspend fun run(args: JsonObject): RemoteCommandAnswer {
        val audio = audioManager()
        val stream = args.get(ARG_STREAM)?.takeIf { it.isJsonPrimitive }?.asString
        return RemoteCommandAnswer.done(
            JsonObject().apply {
                if (stream == null) {
                    STREAMS.keys.filterNot { it == "master" }.forEach { name ->
                        add(name, streamLevel(audio, name))
                    }
                } else {
                    addProperty(ARG_STREAM, stream)
                    add(stream, streamLevel(audio, stream))
                }
            },
        )
    }

    private fun streamLevel(audio: AudioManager, name: String): JsonObject = JsonObject().apply {
        val streamType = STREAMS.getValue(name)
        addProperty(KEY_LEVEL, audio.getStreamVolume(streamType))
        addProperty(KEY_MAX, audio.getStreamMaxVolume(streamType))
    }

    private fun audioManager(): AudioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    companion object {
        const val NAME = "device volume-get"
        const val ARG_STREAM = "stream"
        const val KEY_LEVEL = "level"
        const val KEY_MAX = "max"
        val SPEC = RemoteVerbSpec(
            name = NAME,
            summary = "Read this device's volume, one stream or all of them.",
            riskClass = RemoteRiskClass.SAFE,
            confirm = RemoteConfirm.GRANT,
            args = listOf(
                RemoteVerbArg(
                    ARG_STREAM,
                    RemoteArgKind.ENUM,
                    "which stream to read: media, ring, alarm or master",
                    values = STREAMS.keys.toList(),
                ),
            ),
        )
    }
}

/** `device volume-set` of REMOTE-CONTROL rule 19: sets a level, a delta or the mute of one stream. */
class DeviceVolumeSetRemoteVerb @Inject constructor(
    @ApplicationContext private val context: Context,
) : RemoteVerbHandler {
    override val spec: RemoteVerbSpec = SPEC

    override fun describe(context: Context, args: JsonObject): String =
        context.getString(R.string.remote_command_verb_device_volume_set)

    override suspend fun run(args: JsonObject): RemoteCommandAnswer {
        Timber.d("S5240: device volume-set run on the target")
        val audio = audioManager()
        val stream = args.get(ARG_STREAM)?.takeIf { it.isJsonPrimitive }?.asString ?: DEFAULT_STREAM
        val streamType = STREAMS[stream] ?: return RemoteCommandAnswer.badArgument()
        val max = audio.getStreamMaxVolume(streamType)
        val mute = args.get(ARG_MUTE)?.takeIf { it.isJsonPrimitive }?.asBoolean
        val level = args.get(ARG_LEVEL)?.takeIf { it.isJsonPrimitive }?.asInt
        val delta = args.get(ARG_DELTA)?.takeIf { it.isJsonPrimitive }?.asInt
        return when {
            mute != null -> RemoteCommandAnswer.done(apply(audio, stream, streamType, mute))
            level != null -> RemoteCommandAnswer.done(applyLevel(audio, stream, streamType, level, max))
            delta != null -> RemoteCommandAnswer.done(applyDelta(audio, stream, streamType, delta, max))
            else -> RemoteCommandAnswer.badArgument()
        }
    }

    private fun apply(audio: AudioManager, stream: String, streamType: Int, mute: Boolean): JsonObject {
        audio.adjustStreamVolume(
            streamType,
            if (mute) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE,
            FLAGS_NONE,
        )
        return result(audio, stream, streamType)
    }

    private fun applyLevel(
        audio: AudioManager,
        stream: String,
        streamType: Int,
        level: Int,
        max: Int,
    ): JsonObject {
        val target = (level.coerceIn(PERCENT_MIN, PERCENT_MAX) * max / PERCENT_DIVISOR.toDouble()).roundToInt()
        audio.setStreamVolume(streamType, target, FLAGS_NONE)
        return result(audio, stream, streamType)
    }

    private fun applyDelta(
        audio: AudioManager,
        stream: String,
        streamType: Int,
        delta: Int,
        max: Int,
    ): JsonObject {
        val bounded = delta.coerceIn(DELTA_PERCENT_MIN, PERCENT_MAX)
        repeat(kotlin.math.abs(bounded * max / PERCENT_DIVISOR)) {
            audio.adjustStreamVolume(
                streamType,
                if (bounded > 0) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER,
                FLAGS_NONE,
            )
        }
        return result(audio, stream, streamType)
    }

    private fun result(audio: AudioManager, stream: String, streamType: Int): JsonObject = JsonObject().apply {
        addProperty(ARG_STREAM, stream)
        addProperty(DeviceVolumeGetRemoteVerb.KEY_LEVEL, audio.getStreamVolume(streamType))
        addProperty(DeviceVolumeGetRemoteVerb.KEY_MAX, audio.getStreamMaxVolume(streamType))
    }

    private fun audioManager(): AudioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    companion object {
        const val NAME = "device volume-set"
        const val ARG_LEVEL = "level"
        const val ARG_DELTA = "delta"
        const val ARG_MUTE = "mute"
        const val ARG_STREAM = "stream"
        private const val DEFAULT_STREAM = "media"

        /** The rule-19 percent scale: levels and deltas are percent of the stream's maximum. */
        const val PERCENT_MIN = 0
        const val PERCENT_MAX = 100
        const val DELTA_PERCENT_MIN = -100
        const val PERCENT_DIVISOR = 100
        const val FLAGS_NONE = 0
        val SPEC = RemoteVerbSpec(
            name = NAME,
            summary = "Set this device's volume by level, by change or by mute.",
            riskClass = RemoteRiskClass.SAFE,
            confirm = RemoteConfirm.GRANT,
            args = listOf(
                RemoteVerbArg(ARG_LEVEL, RemoteArgKind.INT, "the level to set, 0 to 100 percent"),
                RemoteVerbArg(ARG_DELTA, RemoteArgKind.INT, "the change in percent, negative to lower"),
                RemoteVerbArg(ARG_MUTE, RemoteArgKind.BOOL, "true to mute the stream, false to unmute"),
                RemoteVerbArg(
                    ARG_STREAM,
                    RemoteArgKind.ENUM,
                    "which stream to set: media, ring, alarm or master",
                    values = STREAMS.keys.toList(),
                ),
            ),
        )
    }
}

/** `device media-control` of REMOTE-CONTROL rule 19: one media key through `dispatchMediaKeyEvent`. */
class DeviceMediaControlRemoteVerb @Inject constructor(
    @ApplicationContext private val context: Context,
) : RemoteVerbHandler {
    override val spec: RemoteVerbSpec = SPEC

    override fun describe(context: Context, args: JsonObject): String =
        context.getString(R.string.remote_command_verb_device_media_control)

    override suspend fun run(args: JsonObject): RemoteCommandAnswer {
        val action = args.get(ARG_ACTION)?.takeIf { it.isJsonPrimitive }?.asString
        val keyCode = action?.let(KEYCODES::get)
        return if (keyCode == null) {
            RemoteCommandAnswer.badArgument()
        } else {
            val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
            audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
            RemoteCommandAnswer.done(JsonObject().apply { addProperty(ARG_ACTION, action) })
        }
    }

    companion object {
        const val NAME = "device media-control"
        const val ARG_ACTION = "action"

        /** The rule-19 actions and the media keycodes they press. */
        val KEYCODES: Map<String, Int> = mapOf(
            "play-pause" to KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            "next" to KeyEvent.KEYCODE_MEDIA_NEXT,
            "previous" to KeyEvent.KEYCODE_MEDIA_PREVIOUS,
            "stop" to KeyEvent.KEYCODE_MEDIA_STOP,
        )
        val SPEC = RemoteVerbSpec(
            name = NAME,
            summary = "Press one media key on this device: play-pause, next, previous or stop.",
            riskClass = RemoteRiskClass.SAFE,
            confirm = RemoteConfirm.GRANT,
            args = listOf(
                RemoteVerbArg(
                    ARG_ACTION,
                    RemoteArgKind.ENUM,
                    "the media key to press",
                    required = true,
                    values = KEYCODES.keys.toList(),
                ),
            ),
        )
    }
}
