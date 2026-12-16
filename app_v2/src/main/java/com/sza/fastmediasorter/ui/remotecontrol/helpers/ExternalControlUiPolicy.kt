package com.sza.fastmediasorter.ui.remotecontrol.helpers

import com.sza.fastmediasorter.domain.model.ExchangeSealState
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.remotecontrol.RemoteRiskClass
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbSpec
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTransport
import java.util.Locale

/**
 * Pure ordering and reachability rules for the External control screen.
 * Kept free of Android view state so JVM tests cover every invariant.
 */
internal object ExternalControlUiPolicy {

    private val DEVICE_ORDER: Comparator<SftpRendezvousDevice> = compareBy<SftpRendezvousDevice>(
        { !it.isOnline },
        { it.deviceName.lowercase(Locale.ROOT) },
        { it.product.lowercase(Locale.ROOT) },
        { it.deviceId },
    )

    private val CONTROLLER_ORDER: Comparator<RemoteControlController> = compareBy<RemoteControlController>(
        { !it.device.isOnline },
        { it.device.deviceName.lowercase(Locale.ROOT) },
        { it.device.product.lowercase(Locale.ROOT) },
        { it.transport.ordinal },
        { it.device.deviceId },
    )

    private val TARGET_ORDER: Comparator<RemoteControlTarget> = compareBy<RemoteControlTarget>(
        { !isTargetPickable(it) },
        { !it.device.isOnline },
        { it.device.deviceName.lowercase(Locale.ROOT) },
        { it.device.product.lowercase(Locale.ROOT) },
        { it.device.deviceId },
    )

    fun isTargetPickable(target: RemoteControlTarget): Boolean =
        target.sealState == ExchangeSealState.TRUSTED &&
            (target.device.isOnline || target.transport == RemoteTransport.VIA_GD)

    /** Deterministic online-first order with product and id tie-breakers so devices never jump between renders. */
    fun sortDevices(devices: List<SftpRendezvousDevice>): List<SftpRendezvousDevice> =
        devices.sortedWith(DEVICE_ORDER)

    /** Deterministic online-first order across carriers, keeping each carrier entry separate. */
    fun sortControllers(controllers: List<RemoteControlController>): List<RemoteControlController> =
        controllers.sortedWith(CONTROLLER_ORDER)

    /** Pickable targets first, unreachable targets last (WINDOW.md 0.20 section 4 C1). */
    fun sortTargets(targets: List<RemoteControlTarget>): List<RemoteControlTarget> =
        targets.sortedWith(TARGET_ORDER)

    /** Groups accepted target commands in the fixed REMOTE-CONTROL risk-class order. */
    fun groupAcceptedCommands(commands: List<RemoteVerbSpec>): List<Pair<RemoteRiskClass, List<RemoteVerbSpec>>> =
        RemoteRiskClass.entries.mapNotNull { risk ->
            commands.filter { it.riskClass == risk }.takeIf { it.isNotEmpty() }?.let { risk to it }
        }
}
