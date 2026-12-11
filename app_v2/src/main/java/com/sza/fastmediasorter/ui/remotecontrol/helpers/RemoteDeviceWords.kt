package com.sza.fastmediasorter.ui.remotecontrol.helpers

import android.content.Context
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.remotecontrol.controller.DriveCommandSendManager
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTransport
import com.sza.fastmediasorter.ui.browse.AdapterFileInfoFormatter

/** How a device of the account is named in the External control window, in both roles. */
internal object RemoteDeviceWords {

    /** The program name of DEVICE-EXCHANGE item CX. */
    fun program(context: Context, product: String): String {
        val name = when (product) {
            "fms-android", "fms-wear" -> R.string.external_control_program_fms_android
            "fms-windows" -> R.string.external_control_program_fms_windows
            "fms-web" -> R.string.external_control_program_fms_web
            "streamsplayer-android", "streamsplayer-wear" -> R.string.external_control_program_streamsplayer_android
            "streamsplayer-windows" -> R.string.external_control_program_streamsplayer_windows
            "cyrflip-windows" -> R.string.external_control_program_cyrflip_windows
            else -> R.string.external_control_program_other
        }
        return context.getString(name)
    }

    /** `transport-server` or `transport-via-gd` of WINDOW.md section 6, the carrier beside a C1 row. */
    fun transport(context: Context, transport: RemoteTransport): String = when (transport) {
        RemoteTransport.SERVER -> context.getString(R.string.external_control_transport_server)
        RemoteTransport.VIA_GD -> context.getString(R.string.external_control_transport_via_gd)
    }

    /** The waiting line of C2: a Drive wait names its polling bound, never reads as instant (rule 24, case W9). */
    fun waiting(
        context: Context,
        transport: RemoteTransport,
        waitMinutes: Long = DriveCommandSendManager.WAIT_MINUTES,
    ): String = when (transport) {
        RemoteTransport.SERVER -> context.getString(R.string.external_control_waiting)
        RemoteTransport.VIA_GD -> context.getString(
            R.string.external_control_waiting_gd,
            waitMinutes,
        )
    }

    fun presence(context: Context, device: SftpRendezvousDevice): String = if (device.isOnline) {
        context.getString(R.string.external_control_online)
    } else {
        context.getString(
            R.string.external_control_offline_since,
            AdapterFileInfoFormatter.formatTimestamp(context, device.updatedAtMs),
        )
    }
}
