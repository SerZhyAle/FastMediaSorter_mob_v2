package com.sza.fastmediasorter.ui.remotecontrol.helpers

import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.remotecontrol.RemoteRiskClass
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbSpec
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTargetVerb
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTransport
import com.sza.fastmediasorter.ui.remotecontrol.ExternalControlTargetsViewModel
import java.util.Locale

internal enum class ControllerFilterMode {
    ALL,
    ALLOWED,
    ONLINE,
}

internal enum class TargetFilterMode {
    ALL,
    ONLINE,
    SERVER,
    DRIVE,
}

internal data class TargetVerbGroup(
    val riskClass: RemoteRiskClass?,
    val verbs: List<RemoteTargetVerb>,
)

/**
 * Pure layout, filtering, and command-grouping rules for the External control screen.
 * Kept free of Android view state so JVM tests cover every threshold and ordering invariant.
 */
internal object ExternalControlUiPolicy {

    const val FILTER_BAR_MIN_DEVICES = 4
    const val SEARCH_BAR_MIN_DEVICES = 7
    const val VERB_GROUP_MIN_COUNT = 6

    private val DEVICE_ORDER: Comparator<SftpRendezvousDevice> = compareBy<SftpRendezvousDevice>(
        { !it.isOnline },
        { it.deviceName.lowercase(Locale.ROOT) },
        { it.product.lowercase(Locale.ROOT) },
        { it.deviceId },
    )

    private val TARGET_ORDER: Comparator<RemoteControlTarget> = compareBy<RemoteControlTarget>(
        { !it.device.isOnline },
        { it.device.deviceName.lowercase(Locale.ROOT) },
        { it.device.product.lowercase(Locale.ROOT) },
        { it.device.deviceId },
    )

    /** Deterministic online-first order with product and id tie-breakers so devices never jump between renders. */
    fun sortDevices(devices: List<SftpRendezvousDevice>): List<SftpRendezvousDevice> =
        devices.sortedWith(DEVICE_ORDER)

    /** Deterministic online-first order for C1 target tiles so tapping a device never lands on a shifted row. */
    fun sortTargets(targets: List<RemoteControlTarget>): List<RemoteControlTarget> =
        targets.sortedWith(TARGET_ORDER)

    /** Omits the self-listing `commands` verb from C2 because the chosen device's command list is already shown. */
    fun visibleTargetVerbs(verbs: List<RemoteTargetVerb>): List<RemoteTargetVerb> =
        verbs.filterNot { it.name == ExternalControlTargetsViewModel.VERB_COMMANDS }

    fun resolveTileColumns(contentWidthPx: Int, minTileWidthPx: Int, maxColumns: Int): Int {
        if (contentWidthPx <= 0) return 1
        val safeMin = minTileWidthPx.coerceAtLeast(1)
        val safeMax = maxColumns.coerceAtLeast(1)
        return (contentWidthPx / safeMin).coerceIn(1, safeMax)
    }

    fun filterControllers(
        devices: List<SftpRendezvousDevice>,
        grantedIds: Set<String>,
        mode: ControllerFilterMode,
        query: String,
        programName: (String) -> String,
    ): List<SftpRendezvousDevice> {
        val needle = query.trim().lowercase()
        return devices.filter { device ->
            val modeMatch = when (mode) {
                ControllerFilterMode.ALL -> true
                ControllerFilterMode.ALLOWED -> device.deviceId in grantedIds
                ControllerFilterMode.ONLINE -> device.isOnline
            }
            modeMatch && matchesQuery(device, needle, programName)
        }
    }

    fun filterTargets(
        targets: List<RemoteControlTarget>,
        mode: TargetFilterMode,
        query: String,
        programName: (String) -> String,
    ): List<RemoteControlTarget> {
        val needle = query.trim().lowercase()
        return targets.filter { target ->
            val modeMatch = when (mode) {
                TargetFilterMode.ALL -> true
                TargetFilterMode.ONLINE -> target.device.isOnline
                TargetFilterMode.SERVER -> target.transport == RemoteTransport.SERVER
                TargetFilterMode.DRIVE -> target.transport == RemoteTransport.VIA_GD
            }
            modeMatch && matchesQuery(target.device, needle, programName)
        }
    }

    /** Groups remote target verbs in the fixed REMOTE-CONTROL risk-class order, placing untyped verbs last. */
    fun groupTargetVerbs(verbs: List<RemoteTargetVerb>): List<TargetVerbGroup> {
        val byClass = verbs.groupBy { it.riskClass }
        val ordered = RemoteRiskClass.entries.mapNotNull { risk ->
            byClass[risk]?.takeIf { it.isNotEmpty() }?.let { TargetVerbGroup(risk, it) }
        }
        val untyped = byClass[null]?.takeIf { it.isNotEmpty() }?.let { listOf(TargetVerbGroup(null, it)) }.orEmpty()
        return ordered + untyped
    }

    /** Groups accepted target commands in the fixed REMOTE-CONTROL risk-class order. */
    fun groupAcceptedCommands(commands: List<RemoteVerbSpec>): List<Pair<RemoteRiskClass, List<RemoteVerbSpec>>> =
        RemoteRiskClass.entries.mapNotNull { risk ->
            commands.filter { it.riskClass == risk }.takeIf { it.isNotEmpty() }?.let { risk to it }
        }

    fun shouldExpandVerbGroupByDefault(riskClass: RemoteRiskClass?, hasActiveOrAnsweredRun: Boolean): Boolean =
        riskClass == RemoteRiskClass.SAFE || hasActiveOrAnsweredRun

    private fun matchesQuery(
        device: SftpRendezvousDevice,
        needle: String,
        programName: (String) -> String,
    ): Boolean {
        if (needle.isEmpty()) return true
        return device.deviceName.lowercase().contains(needle) ||
            programName(device.product).lowercase().contains(needle)
    }
}
