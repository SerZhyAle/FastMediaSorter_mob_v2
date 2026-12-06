package com.sza.fastmediasorter.domain.remotecontrol.verbs

import android.content.Context
import com.google.gson.JsonObject
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandAnswer
import com.sza.fastmediasorter.domain.remotecontrol.RemoteConfirm
import com.sza.fastmediasorter.domain.remotecontrol.RemoteRiskClass
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbHandler
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbSpec
import javax.inject.Inject

/**
 * `device power-cancel` of REMOTE-CONTROL rule 19. Android runs no power verb, so no countdown ever stands on
 * this phone (rule 20's table omits them all); the verb answers what the contract's table says it must.
 */
class DevicePowerCancelRemoteVerb @Inject constructor() : RemoteVerbHandler {
    override val spec: RemoteVerbSpec = SPEC

    override fun describe(context: Context, args: JsonObject): String =
        context.getString(R.string.remote_command_verb_device_power_cancel)

    override suspend fun run(args: JsonObject): RemoteCommandAnswer = RemoteCommandAnswer.done(
        JsonObject().apply { addProperty(KEY_CANCELLED, false) },
    )

    companion object {
        const val NAME = "device power-cancel"
        const val KEY_CANCELLED = "cancelled"
        val SPEC = RemoteVerbSpec(
            name = NAME,
            summary = "Cancel this device's pending power countdown; nothing ever stands on this phone.",
            riskClass = RemoteRiskClass.SAFE,
            confirm = RemoteConfirm.GRANT,
        )
    }
}
