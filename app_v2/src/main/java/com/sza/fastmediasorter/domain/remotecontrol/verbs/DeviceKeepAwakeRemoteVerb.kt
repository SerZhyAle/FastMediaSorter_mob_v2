package com.sza.fastmediasorter.domain.remotecontrol.verbs

import android.content.Context
import android.os.PowerManager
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Holds the wakelock the `device keep-awake` verb asked for, so the verb and `device status` read one truth
 * (REMOTE-CONTROL rule 19). The timeout is the bound: a keep-awake request that outlives it self-releases,
 * which is the battery guard the risk table names; the holder itself never re-arms.
 */
@Singleton
class DeviceKeepAwakeHolder @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    private var wakeLock: PowerManager.WakeLock? = null
    private val state = MutableStateFlow(false)
    val active: StateFlow<Boolean> = state.asStateFlow()

    /** Acquires a partial wakelock for [minutes] or releases what an earlier request held. */
    fun apply(enabled: Boolean, minutes: Int?) {
        val held = wakeLock
        if (!enabled) {
            release(held)
            return
        }
        val bounded = minutes?.coerceIn(MIN_MINUTES, MAX_MINUTES) ?: DEFAULT_MINUTES
        // A non-reference-counted lock drops its pending release on every acquire, so this re-arms the bound.
        if (held?.isHeld == true) held.acquire(bounded * MILLIS_PER_MINUTE) else acquire(bounded)
        state.value = true
    }

    private fun acquire(minutes: Int) {
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
            setReferenceCounted(false)
            acquire(minutes * MILLIS_PER_MINUTE)
        }
    }

    private fun release(lock: PowerManager.WakeLock?) {
        if (lock?.isHeld == true) lock.release()
        wakeLock = null
        state.value = false
    }

    private companion object {
        const val WAKE_LOCK_TAG = "fms:RemoteControlKeepAwake"
        const val MILLIS_PER_MINUTE = 60_000L

        // A day is the ceiling: a longer hold serves no keep-awake request and only drains the battery.
        const val MIN_MINUTES = 1
        const val MAX_MINUTES = 1_440
        const val DEFAULT_MINUTES = 30
    }
}

/** `device keep-awake` of REMOTE-CONTROL rule 19: holds or releases this device's wakelock, bounded by minutes. */
class DeviceKeepAwakeRemoteVerb @Inject constructor(
    private val holder: DeviceKeepAwakeHolder,
) : RemoteVerbHandler {
    override val spec: RemoteVerbSpec = SPEC

    override fun describe(context: Context, args: JsonObject): String =
        context.getString(R.string.remote_command_verb_device_keep_awake)

    override suspend fun run(args: JsonObject): RemoteCommandAnswer {
        val enabled = args.get(ARG_ENABLED)?.asBoolean ?: false
        val minutes = args.get(ARG_MINUTES)?.takeIf { it.isJsonPrimitive }?.asInt
        holder.apply(enabled, minutes)
        return RemoteCommandAnswer.done(
            JsonObject().apply {
                addProperty(KEY_KEEP_AWAKE, enabled)
                minutes?.let { addProperty(ARG_MINUTES, it) }
            },
        )
    }

    companion object {
        const val ARG_ENABLED = "enabled"
        const val ARG_MINUTES = "minutes"
        const val KEY_KEEP_AWAKE = "keepAwake"
        val SPEC = RemoteVerbSpec(
            name = "device keep-awake",
            summary = "Keep this device awake for a while, or let it sleep again.",
            riskClass = RemoteRiskClass.SAFE,
            confirm = RemoteConfirm.GRANT,
            args = listOf(
                RemoteVerbArg(ARG_ENABLED, RemoteArgKind.BOOL, "whether to keep the device awake", required = true),
                RemoteVerbArg(ARG_MINUTES, RemoteArgKind.INT, "how long to hold, in minutes (1 to 1440)"),
            ),
        )
    }
}
