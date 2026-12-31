package com.sza.fastmediasorter.ui.remotecontrol.helpers

import android.content.Context
import androidx.annotation.StringRes
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.remotecontrol.RemoteRiskClass
import com.sza.fastmediasorter.domain.remotecontrol.controller.DriveCommandSendManager
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTransport
import com.sza.fastmediasorter.ui.browse.AdapterFileInfoFormatter

/** How a device of the account is named in the External control window, in both roles. */
internal object RemoteDeviceWords {

    /**
     * The program name of DEVICE-EXCHANGE item CX, or raw `product` when unknown (section 6.1 and
     * 1.44 section 68 item JA DN-3). Falls back to "Another program" only when [product] is blank.
     */
    fun program(context: Context, product: String): String =
        knownProgramNameRes(product)?.let(context::getString)
            ?: product.trim().takeIf(String::isNotEmpty)
            ?: context.getString(R.string.external_control_program_other)

    @StringRes
    internal fun knownProgramNameRes(product: String): Int? = when (product) {
        "fms-android" -> R.string.external_control_program_fms_android
        "fms-wear" -> R.string.external_control_program_fms_wear
        "fms-windows" -> R.string.external_control_program_fms_windows
        "fms-web" -> R.string.external_control_program_fms_web
        "streamsplayer-android" -> R.string.external_control_program_streamsplayer_android
        "streamsplayer-wear" -> R.string.external_control_program_streamsplayer_wear
        "streamsplayer-windows" -> R.string.external_control_program_streamsplayer_windows
        "cyrflip-windows" -> R.string.external_control_program_cyrflip_windows
        "filedo-windows" -> R.string.external_control_program_filedo_windows
        else -> null
    }

    @StringRes
    internal fun programNameRes(product: String): Int =
        knownProgramNameRes(product) ?: R.string.external_control_program_other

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

    /** DEVICE-EXCHANGE 1.34 item HN: offline presence reads lastSeen only and never falls back to updatedAt. */
    internal fun offlineSeenMs(device: SftpRendezvousDevice): Long? = device.lastSeenMs?.takeIf { it > 0L }

    /** REMOTE-CONTROL 0.22 (WINDOW.md 6): devices without command-v1 are controllers, not failed targets. */
    @StringRes
    internal fun offlinePresenceStringRes(device: SftpRendezvousDevice): Int =
        if (SftpRendezvousDevice.CAPABILITY_COMMAND_V1 in device.capabilities) {
            R.string.external_control_offline_since
        } else {
            R.string.external_control_last_seen
        }

    fun presence(context: Context, device: SftpRendezvousDevice): String = if (device.isOnline) {
        context.getString(R.string.external_control_online)
    } else {
        val seenMs = offlineSeenMs(device)
        if (seenMs != null) {
            context.getString(
                offlinePresenceStringRes(device),
                AdapterFileInfoFormatter.formatTimestamp(context, seenMs),
            )
        } else {
            context.getString(R.string.exchange_devices_device_offline)
        }
    }

    /** True when the remote target runs on Windows (or is unknown, so Windows sign-in advice remains helpful). */
    fun isWindowsProduct(product: String?): Boolean =
        product == null || product.endsWith(WINDOWS_PRODUCT_SUFFIX)

    /** Controller-side class label avoiding "this device" phrasing that reads as the phone itself on C2. */
    @StringRes
    fun controllerClassLabel(riskClass: RemoteRiskClass): Int = when (riskClass) {
        RemoteRiskClass.SAFE -> R.string.external_control_class_safe
        RemoteRiskClass.READS_USER_DATA -> R.string.external_control_class_reads_user_data
        RemoteRiskClass.WRITES_USER_DATA -> R.string.external_control_class_writes_user_data
        RemoteRiskClass.LEAVES_MACHINE -> R.string.external_control_controller_class_leaves_machine
        RemoteRiskClass.DEVICE_POWER -> R.string.external_control_controller_class_device_power
        RemoteRiskClass.RUNS_CODE -> R.string.external_control_controller_class_runs_code
    }

    private const val WINDOWS_PRODUCT_SUFFIX = "-windows"
}
