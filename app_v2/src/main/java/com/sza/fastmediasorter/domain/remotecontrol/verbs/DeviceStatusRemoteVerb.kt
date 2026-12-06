package com.sza.fastmediasorter.domain.remotecontrol.verbs

import android.app.KeyguardManager
import android.content.Context
import android.media.AudioManager
import android.os.BatteryManager
import android.os.PowerManager
import android.os.SystemClock
import com.google.gson.JsonObject
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.remotecontrol.RemoteArgKind
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandAnswer
import com.sza.fastmediasorter.domain.remotecontrol.RemoteConfirm
import com.sza.fastmediasorter.domain.remotecontrol.RemoteRiskClass
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbHandler
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbReturn
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbSpec
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject

/**
 * `device status` of REMOTE-CONTROL rule 19: the Android columns of the table - battery and charging,
 * uptime/idle, screen/lock, the stream volumes and the keep-awake state the `device keep-awake` verb holds.
 */
class DeviceStatusRemoteVerb @Inject constructor(
    @ApplicationContext private val context: Context,
    private val keepAwake: DeviceKeepAwakeHolder,
) : RemoteVerbHandler {
    override val spec: RemoteVerbSpec = SPEC

    override fun describe(context: Context, args: JsonObject): String =
        context.getString(R.string.remote_command_verb_device_status)

    override suspend fun run(args: JsonObject): RemoteCommandAnswer = RemoteCommandAnswer.done(
        JsonObject().apply {
            addProperty(KEY_BATTERY, batteryPercent())
            addProperty(KEY_CHARGING, batteryCharging())
            addProperty(KEY_UPTIME_SECONDS, SystemClock.elapsedRealtime() / MILLIS_PER_SECOND)
            addProperty(KEY_IDLE, powerManager.isDeviceIdleMode)
            addProperty(KEY_SCREEN_ON, powerManager.isInteractive)
            addProperty(KEY_LOCKED, keyguardManager.isKeyguardLocked)
            add(KEY_VOLUMES, streamVolumes())
            addProperty(KEY_KEEP_AWAKE, keepAwake.active.value)
        },
    )

    // The same stream set `device volume-get` reads; kept local so this verb stands alone (rule 19's columns).
    private fun streamVolumes(): JsonObject = JsonObject().apply {
        val audio = audioManager()
        STREAMS.forEach { (name, streamType) ->
            add(
                name,
                JsonObject().apply {
                    addProperty("level", audio.getStreamVolume(streamType))
                    addProperty("max", audio.getStreamMaxVolume(streamType))
                },
            )
        }
    }

    private fun audioManager(): AudioManager =
        context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private fun batteryPercent(): Int =
        (context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager)
            .getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            .coerceAtLeast(0)

    private fun batteryCharging(): Boolean {
        val status = (context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager)
            .getIntProperty(BatteryManager.BATTERY_PROPERTY_STATUS)
        return status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
    }

    private val powerManager: PowerManager
        get() = context.getSystemService(Context.POWER_SERVICE) as PowerManager

    private val keyguardManager: KeyguardManager
        get() = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager

    companion object {
        const val NAME = "device status"
        const val KEY_BATTERY = "battery"
        const val KEY_CHARGING = "charging"
        const val KEY_UPTIME_SECONDS = "uptimeSeconds"
        const val KEY_IDLE = "idle"
        const val KEY_SCREEN_ON = "screenOn"
        const val KEY_LOCKED = "locked"
        const val KEY_VOLUMES = "volumes"
        const val KEY_KEEP_AWAKE = "keepAwake"

        /** The Android streams of the rule-19 table this status answers; `master` is volume-set's alias for media. */
        val STREAMS: List<Pair<String, Int>> = listOf(
            "media" to AudioManager.STREAM_MUSIC,
            "ring" to AudioManager.STREAM_RING,
            "alarm" to AudioManager.STREAM_ALARM,
        )
        private const val MILLIS_PER_SECOND = 1_000L
        val SPEC = RemoteVerbSpec(
            name = NAME,
            summary = "Tell this device's battery, uptime, screen and sound state.",
            riskClass = RemoteRiskClass.SAFE,
            confirm = RemoteConfirm.GRANT,
            returns = listOf(
                RemoteVerbReturn(KEY_BATTERY, RemoteArgKind.INT, "battery charge in percent"),
                RemoteVerbReturn(KEY_CHARGING, RemoteArgKind.BOOL, "whether the battery is charging"),
                RemoteVerbReturn(KEY_UPTIME_SECONDS, RemoteArgKind.INT, "seconds since the device booted"),
                RemoteVerbReturn(KEY_IDLE, RemoteArgKind.BOOL, "whether the device is in doze/idle"),
                RemoteVerbReturn(KEY_SCREEN_ON, RemoteArgKind.BOOL, "whether the screen is on"),
                RemoteVerbReturn(KEY_LOCKED, RemoteArgKind.BOOL, "whether the device is locked"),
                RemoteVerbReturn(KEY_VOLUMES, RemoteArgKind.STRING, "the media, ring and alarm stream volumes"),
                RemoteVerbReturn(KEY_KEEP_AWAKE, RemoteArgKind.BOOL, "whether a keep-awake request holds"),
            ),
        )
    }
}
