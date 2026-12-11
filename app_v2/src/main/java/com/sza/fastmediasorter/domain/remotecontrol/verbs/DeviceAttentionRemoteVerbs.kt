package com.sza.fastmediasorter.domain.remotecontrol.verbs

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.Ringtone
import android.media.RingtoneManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.google.gson.JsonObject
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.di.ApplicationScope
import com.sza.fastmediasorter.core.notification.NotificationIcons
import com.sza.fastmediasorter.domain.remotecontrol.RemoteArgKind
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandAnswer
import com.sza.fastmediasorter.domain.remotecontrol.RemoteConfirm
import com.sza.fastmediasorter.domain.remotecontrol.RemoteRiskClass
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbArg
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbHandler
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbSpec
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/** `device flashlight` of REMOTE-CONTROL rule 19: the torch of the first camera that has one. */
class DeviceFlashlightRemoteVerb @Inject constructor(
    @ApplicationContext private val context: Context,
) : RemoteVerbHandler {
    override val spec: RemoteVerbSpec = SPEC

    override fun available(): Boolean = torchCameraId() != null

    override fun describe(context: Context, args: JsonObject): String =
        context.getString(R.string.remote_command_verb_device_flashlight)

    override suspend fun run(args: JsonObject): RemoteCommandAnswer {
        val enabled = args.get(ARG_ENABLED)?.takeIf { it.isJsonPrimitive }?.asBoolean
        val cameraId = torchCameraId()
        return when {
            enabled == null || cameraId == null -> RemoteCommandAnswer.badArgument()
            else -> {
                val camera = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
                if (runCatching { camera.setTorchMode(cameraId, enabled) }.isSuccess) {
                    RemoteCommandAnswer.done(JsonObject().apply { addProperty(ARG_ENABLED, enabled) })
                } else {
                    RemoteCommandAnswer(
                        RemoteCommandAnswer.STATUS_FAILED,
                        RemoteCommandAnswer.EXIT_FAILED,
                        message = "The torch refused the request.",
                    )
                }
            }
        }
    }

    private fun torchCameraId(): String? {
        val camera = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        return camera.cameraIdList.firstOrNull { id ->
            camera.getCameraCharacteristics(id)
                .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        }
    }

    companion object {
        const val NAME = "device flashlight"
        const val ARG_ENABLED = "enabled"
        val SPEC = RemoteVerbSpec(
            name = NAME,
            summary = "Turn this device's flashlight on or off.",
            riskClass = RemoteRiskClass.SAFE,
            confirm = RemoteConfirm.GRANT,
            args = listOf(
                RemoteVerbArg(ARG_ENABLED, RemoteArgKind.BOOL, "true to turn the flashlight on", required = true),
            ),
        )
    }
}

/**
 * Holds the chime a `device ring` request opened, so `--stop` can end it and the request's bound is kept even
 * after the answer left (rule 19: `--seconds 5..60`, `--stop`).
 */
@Singleton
class DeviceRingHolder @Inject constructor(
    @ApplicationContext private val context: Context,
    @ApplicationScope private val scope: CoroutineScope,
) {
    private var ringJob: Job? = null
    private var current: Ringtone? = null

    /** Stops any chime that runs, then replays the default ringtone until [seconds] have passed. */
    fun start(seconds: Int) {
        stop()
        ringJob = scope.launch {
            val deadline = System.currentTimeMillis() + seconds * MILLIS_PER_SECOND
            while (System.currentTimeMillis() < deadline) {
                val ringtone = RingtoneManager.getRingtone(
                    context,
                    RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE),
                )
                current = ringtone
                ringtone.play()
                delay(REPLAY_DELAY_MS)
                current = null
            }
        }
    }

    fun stop() {
        ringJob?.cancel()
        ringJob = null
        current?.stop()
        current = null
    }

    companion object {
        const val MILLIS_PER_SECOND = 1_000L

        /** A ringtone clip outlasts this replay gap only by its own length, which is the chime's cadence. */
        const val REPLAY_DELAY_MS = 2_000L
    }
}

/** `device ring` of REMOTE-CONTROL rule 19: a find-my-device chime for 5 to 60 seconds, stoppable. */
class DeviceRingRemoteVerb @Inject constructor(
    private val holder: DeviceRingHolder,
) : RemoteVerbHandler {
    override val spec: RemoteVerbSpec = SPEC

    override fun describe(context: Context, args: JsonObject): String =
        context.getString(R.string.remote_command_verb_device_ring)

    override suspend fun run(args: JsonObject): RemoteCommandAnswer {
        val stop = args.get(ARG_STOP)?.takeIf { it.isJsonPrimitive }?.asBoolean == true
        val seconds = args.get(ARG_SECONDS)?.takeIf { it.isJsonPrimitive }?.asInt ?: DEFAULT_SECONDS
        if (stop) {
            holder.stop()
            return RemoteCommandAnswer.done(JsonObject().apply { addProperty(ARG_STOP, true) })
        }
        val bounded = seconds.coerceIn(MIN_SECONDS, MAX_SECONDS)
        holder.start(bounded)
        return RemoteCommandAnswer.done(JsonObject().apply { addProperty(ARG_SECONDS, bounded) })
    }

    companion object {
        const val NAME = "device ring"
        const val ARG_SECONDS = "seconds"
        const val ARG_STOP = "stop"
        const val MIN_SECONDS = 5
        const val MAX_SECONDS = 60
        const val DEFAULT_SECONDS = 30
        val SPEC = RemoteVerbSpec(
            name = NAME,
            summary = "Make this device ring for a few seconds, or stop the ringing.",
            riskClass = RemoteRiskClass.SAFE,
            confirm = RemoteConfirm.GRANT,
            args = listOf(
                RemoteVerbArg(ARG_SECONDS, RemoteArgKind.INT, "how long to ring, 5 to 60 seconds"),
                RemoteVerbArg(ARG_STOP, RemoteArgKind.BOOL, "true to stop the ringing"),
            ),
        )
    }
}

/** `device notify` of REMOTE-CONTROL rule 19: one high-priority local notification with the given words. */
class DeviceNotifyRemoteVerb @Inject constructor(
    @ApplicationContext private val context: Context,
) : RemoteVerbHandler {
    override val spec: RemoteVerbSpec = SPEC

    // Rule 20 read the same way: a notification the person has turned off can never be shown.
    override fun available(): Boolean = NotificationManagerCompat.from(context).areNotificationsEnabled()

    override fun describe(context: Context, args: JsonObject): String =
        context.getString(R.string.remote_command_verb_device_notify)

    override suspend fun run(args: JsonObject): RemoteCommandAnswer {
        val title = args.get(ARG_TITLE)?.takeIf { it.isJsonPrimitive }?.asString
            ?: return RemoteCommandAnswer.badArgument()
        val text = args.get(ARG_TEXT)?.takeIf { it.isJsonPrimitive }?.asString
        val sound = args.get(ARG_SOUND)?.takeIf { it.isJsonPrimitive }?.asBoolean == true
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_HIGH),
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(NotificationIcons.STATUS_BAR)
            .setContentTitle(title)
            .setContentText(text ?: "")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setSilent(!sound)
            .setAutoCancel(true)
            .build()
        val posted = try {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
            true
        } catch (e: SecurityException) {
            // POST_NOTIFICATIONS revoked after available() offered the verb: the controller is told
            // the target refused rather than receiving a "done" for a notification nobody sees.
            Timber.i(e, "DeviceNotifyRemoteVerb: post refused - POST_NOTIFICATIONS not granted")
            false
        }
        return if (posted) {
            RemoteCommandAnswer.done(JsonObject().apply { addProperty(ARG_TITLE, title) })
        } else {
            RemoteCommandAnswer.notPermitted()
        }
    }

    companion object {
        const val NAME = "device notify"
        const val ARG_TITLE = "title"
        const val ARG_TEXT = "text"
        const val ARG_SOUND = "sound"
        private const val CHANNEL_ID = "remote_control_notify"
        private const val CHANNEL_NAME = "Remote control"
        private const val NOTIFICATION_ID = 1_001
        val SPEC = RemoteVerbSpec(
            name = NAME,
            summary = "Show a notification on this device with the given title and text.",
            riskClass = RemoteRiskClass.SAFE,
            confirm = RemoteConfirm.GRANT,
            args = listOf(
                RemoteVerbArg(ARG_TITLE, RemoteArgKind.STRING, "the notification title", required = true),
                RemoteVerbArg(ARG_TEXT, RemoteArgKind.STRING, "the notification text"),
                RemoteVerbArg(ARG_SOUND, RemoteArgKind.BOOL, "true to play a sound with it"),
            ),
        )
    }
}
