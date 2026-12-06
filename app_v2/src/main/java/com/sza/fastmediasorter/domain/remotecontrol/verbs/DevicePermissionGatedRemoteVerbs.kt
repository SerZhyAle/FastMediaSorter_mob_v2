package com.sza.fastmediasorter.domain.remotecontrol.verbs

import android.app.NotificationManager
import android.content.Context
import android.provider.Settings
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
import javax.inject.Inject

/**
 * `device brightness-set` of REMOTE-CONTROL rule 19. Rule 20: the verb is absent from the manifest until the
 * person has given the WRITE_SETTINGS opt-in, so a controller never sees a verb that would fail at runtime.
 */
class DeviceBrightnessRemoteVerb @Inject constructor(
    @ApplicationContext private val context: Context,
) : RemoteVerbHandler {
    override val spec: RemoteVerbSpec = SPEC

    override fun available(): Boolean = Settings.System.canWrite(context)

    override fun describe(context: Context, args: JsonObject): String =
        context.getString(R.string.remote_command_verb_device_brightness_set)

    override suspend fun run(args: JsonObject): RemoteCommandAnswer {
        val level = args.get(ARG_LEVEL)?.takeIf { it.isJsonPrimitive }?.asInt
            ?: return RemoteCommandAnswer.badArgument()
        val bounded = level.coerceIn(PERCENT_MIN, PERCENT_MAX)
        // SCREEN_BRIGHTNESS is the platform's 0..255 scale; the contract's arg is percent of it.
        val platform = bounded * BRIGHTNESS_MAX / PERCENT_DIVISOR
        Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, platform)
        return RemoteCommandAnswer.done(JsonObject().apply { addProperty(ARG_LEVEL, bounded) })
    }

    companion object {
        const val NAME = "device brightness-set"
        const val ARG_LEVEL = "level"
        private const val PERCENT_MIN = 0
        private const val PERCENT_MAX = 100
        private const val PERCENT_DIVISOR = 100
        private const val BRIGHTNESS_MAX = 255
        val SPEC = RemoteVerbSpec(
            name = NAME,
            summary = "Set this device's screen brightness in percent.",
            riskClass = RemoteRiskClass.SAFE,
            confirm = RemoteConfirm.GRANT,
            args = listOf(
                RemoteVerbArg(ARG_LEVEL, RemoteArgKind.INT, "the brightness to set, 0 to 100 percent", required = true),
            ),
        )
    }
}

/**
 * `device dnd-set` of REMOTE-CONTROL rule 19. Rule 20: the verb is absent until the person has granted this
 * app notification policy access; with the grant the filter changes, without it the verb is unknown.
 */
class DeviceDndRemoteVerb @Inject constructor(
    @ApplicationContext private val context: Context,
) : RemoteVerbHandler {
    override val spec: RemoteVerbSpec = SPEC

    override fun available(): Boolean = notificationManager().isNotificationPolicyAccessGranted

    override fun describe(context: Context, args: JsonObject): String =
        context.getString(R.string.remote_command_verb_device_dnd_set)

    override suspend fun run(args: JsonObject): RemoteCommandAnswer {
        val enabled = args.get(ARG_ENABLED)?.takeIf { it.isJsonPrimitive }?.asBoolean
            ?: return RemoteCommandAnswer.badArgument()
        notificationManager().setInterruptionFilter(
            if (enabled) {
                NotificationManager.INTERRUPTION_FILTER_NONE
            } else {
                NotificationManager.INTERRUPTION_FILTER_ALL
            },
        )
        return RemoteCommandAnswer.done(JsonObject().apply { addProperty(ARG_ENABLED, enabled) })
    }

    private fun notificationManager(): NotificationManager =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    companion object {
        const val NAME = "device dnd-set"
        const val ARG_ENABLED = "enabled"
        val SPEC = RemoteVerbSpec(
            name = NAME,
            summary = "Turn this device's Do Not Disturb on or off.",
            riskClass = RemoteRiskClass.SAFE,
            confirm = RemoteConfirm.GRANT,
            args = listOf(
                RemoteVerbArg(ARG_ENABLED, RemoteArgKind.BOOL, "true to turn Do Not Disturb on", required = true),
            ),
        )
    }
}
