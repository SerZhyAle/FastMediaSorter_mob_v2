package com.sza.fastmediasorter.ui.remotecontrol

import com.sza.fastmediasorter.domain.model.ExchangeSealState
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.remotecontrol.RemoteConfirm
import com.sza.fastmediasorter.domain.remotecontrol.RemoteRiskClass
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbSpec
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTargetVerb
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTransport
import com.sza.fastmediasorter.ui.remotecontrol.helpers.ControllerFilterMode
import com.sza.fastmediasorter.ui.remotecontrol.helpers.ExternalControlUiPolicy
import com.sza.fastmediasorter.ui.remotecontrol.helpers.RemoteControlTarget
import com.sza.fastmediasorter.ui.remotecontrol.helpers.TargetFilterMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExternalControlUiPolicyTest {

    @Test
    fun `resolveTileColumns scales from one to maxColumns by available width`() {
        assertEquals(1, ExternalControlUiPolicy.resolveTileColumns(0, MIN_TILE_PX, MAX_COLS))
        assertEquals(1, ExternalControlUiPolicy.resolveTileColumns(300, MIN_TILE_PX, MAX_COLS))
        assertEquals(2, ExternalControlUiPolicy.resolveTileColumns(340, MIN_TILE_PX, MAX_COLS))
        assertEquals(3, ExternalControlUiPolicy.resolveTileColumns(640, MIN_TILE_PX, MAX_COLS))
        assertEquals(3, ExternalControlUiPolicy.resolveTileColumns(1200, MIN_TILE_PX, MAX_COLS))
    }

    @Test
    fun `filterControllers applies mode and case-insensitive name or program query`() {
        val phone = device("d1", "Pixel 9", product = "fms-android", online = true)
        val desktop = device("d2", "Office PC", product = "fms-windows", online = false)
        val web = device("d3", "Browser", product = "fms-web", online = true)
        val all = listOf(phone, desktop, web)
        val granted = setOf("d2")
        val programNames = mapOf(
            "fms-android" to "FMS Android",
            "fms-windows" to "FMS Windows",
            "fms-web" to "FMS Web",
        )
        val resolve: (String) -> String = { programNames[it].orEmpty() }

        assertEquals(
            listOf("d2"),
            ExternalControlUiPolicy.filterControllers(all, granted, ControllerFilterMode.ALLOWED, "", resolve)
                .map { it.deviceId },
        )
        assertEquals(
            listOf("d1", "d3"),
            ExternalControlUiPolicy.filterControllers(all, granted, ControllerFilterMode.ONLINE, "", resolve)
                .map { it.deviceId },
        )
        assertEquals(
            listOf("d2"),
            ExternalControlUiPolicy.filterControllers(all, granted, ControllerFilterMode.ALL, "win", resolve)
                .map { it.deviceId },
        )
        assertEquals(
            listOf("d1"),
            ExternalControlUiPolicy.filterControllers(all, granted, ControllerFilterMode.ONLINE, "pixel", resolve)
                .map { it.deviceId },
        )
    }

    @Test
    fun `filterTargets filters by online, transport, and search query`() {
        val serverOnline = target("t1", "Living Room TV", online = true, transport = RemoteTransport.SERVER)
        val serverOffline = target("t2", "Bedroom Tablet", online = false, transport = RemoteTransport.SERVER)
        val driveOnline = target("t3", "Backup PC", online = true, transport = RemoteTransport.VIA_GD)
        val all = listOf(serverOnline, serverOffline, driveOnline)
        val identity: (String) -> String = { it }

        assertEquals(
            listOf("t1", "t3"),
            ExternalControlUiPolicy.filterTargets(all, TargetFilterMode.ONLINE, "", identity)
                .map { it.device.deviceId },
        )
        assertEquals(
            listOf("t1", "t2"),
            ExternalControlUiPolicy.filterTargets(all, TargetFilterMode.SERVER, "", identity)
                .map { it.device.deviceId },
        )
        assertEquals(
            listOf("t3"),
            ExternalControlUiPolicy.filterTargets(all, TargetFilterMode.DRIVE, "", identity)
                .map { it.device.deviceId },
        )
        assertEquals(
            listOf("t2"),
            ExternalControlUiPolicy.filterTargets(all, TargetFilterMode.ALL, "tablet", identity)
                .map { it.device.deviceId },
        )
    }

    @Test
    fun `groupTargetVerbs preserves contract risk class order and places unknown risk last`() {
        val verbs = listOf(
            verb("device shutdown", "device-power"),
            verb("custom-future", "future-risk"),
            verb("share add", "leaves-machine"),
            verb("status", "safe"),
            verb("resource list", "reads-user-data"),
            verb("schedule add", "writes-user-data"),
        )

        val groups = ExternalControlUiPolicy.groupTargetVerbs(verbs)

        assertEquals(
            listOf(
                RemoteRiskClass.SAFE,
                RemoteRiskClass.READS_USER_DATA,
                RemoteRiskClass.WRITES_USER_DATA,
                RemoteRiskClass.LEAVES_MACHINE,
                RemoteRiskClass.DEVICE_POWER,
                null,
            ),
            groups.map { it.riskClass },
        )
    }

    @Test
    fun `groupAcceptedCommands orders classes canonically and omits empty classes`() {
        val commands = listOf(
            RemoteVerbSpec("share add", "Share", RemoteRiskClass.LEAVES_MACHINE, RemoteConfirm.DEVICE),
            RemoteVerbSpec("status", "Status", RemoteRiskClass.SAFE, RemoteConfirm.GRANT),
        )

        val grouped = ExternalControlUiPolicy.groupAcceptedCommands(commands)

        assertEquals(listOf(RemoteRiskClass.SAFE, RemoteRiskClass.LEAVES_MACHINE), grouped.map { it.first })
    }

    @Test
    fun `shouldExpandVerbGroupByDefault opens safe or active groups and folds risky idle groups`() {
        assertTrue(ExternalControlUiPolicy.shouldExpandVerbGroupByDefault(RemoteRiskClass.SAFE, false))
        assertFalse(ExternalControlUiPolicy.shouldExpandVerbGroupByDefault(RemoteRiskClass.WRITES_USER_DATA, false))
        assertTrue(ExternalControlUiPolicy.shouldExpandVerbGroupByDefault(RemoteRiskClass.WRITES_USER_DATA, true))
        assertFalse(ExternalControlUiPolicy.shouldExpandVerbGroupByDefault(null, false))
    }

    @Test
    fun `sortTargets places online devices first then sorts by name product and id`() {
        val offlineAlpha = target("id-1", "Alpha PC", online = false, transport = RemoteTransport.SERVER)
        val onlineZeta = target("id-2", "Zeta PC", online = true, transport = RemoteTransport.SERVER)
        val onlineBetaWin = RemoteControlTarget(
            entryIdentity = "acc",
            device = device("id-4", "SZAMEDIA", product = "fms-windows", online = true),
            sealState = ExchangeSealState.TRUSTED,
            transport = RemoteTransport.SERVER,
        )
        val onlineBetaCyr = RemoteControlTarget(
            entryIdentity = "acc",
            device = device("id-3", "szamedia", product = "cyrflip-windows", online = true),
            sealState = ExchangeSealState.TRUSTED,
            transport = RemoteTransport.SERVER,
        )
        val sorted = ExternalControlUiPolicy.sortTargets(
            listOf(offlineAlpha, onlineZeta, onlineBetaWin, onlineBetaCyr),
        )
        assertEquals(listOf("id-3", "id-4", "id-2", "id-1"), sorted.map { it.device.deviceId })
    }

    @Test
    fun `sortDevices places online controllers first then sorts deterministically`() {
        val offline = device("c1", "A-Phone", online = false)
        val onlineB = device("c2", "B-Phone", online = true)
        val onlineA = device("c3", "a-phone", online = true)
        val sorted = ExternalControlUiPolicy.sortDevices(listOf(offline, onlineB, onlineA))
        assertEquals(listOf("c3", "c2", "c1"), sorted.map { it.deviceId })
    }

    @Test
    fun `visibleTargetVerbs hides self-listing commands verb while keeping all others`() {
        val verbs = listOf(
            verb("commands", "safe"),
            verb("status", "safe"),
            verb("device restart", "device-power"),
        )
        assertEquals(
            listOf("status", "device restart"),
            ExternalControlUiPolicy.visibleTargetVerbs(verbs).map { it.name },
        )
    }

    private fun device(
        id: String,
        name: String,
        product: String = "fms-android",
        online: Boolean = true,
    ) = SftpRendezvousDevice(
        deviceId = id,
        deviceName = name,
        product = product,
        isOnline = online,
    )

    private fun target(
        id: String,
        name: String,
        online: Boolean,
        transport: RemoteTransport,
    ) = RemoteControlTarget(
        entryIdentity = "acc",
        device = device(id, name, online = online),
        sealState = ExchangeSealState.TRUSTED,
        transport = transport,
    )

    private fun verb(name: String, risk: String) = RemoteTargetVerb(
        name = name,
        summary = name,
        risk = risk,
        args = emptyList(),
        timeoutMs = TIMEOUT_MS,
    )

    private companion object {
        const val MIN_TILE_PX = 160
        const val MAX_COLS = 3
        const val TIMEOUT_MS = 15_000L
    }
}
