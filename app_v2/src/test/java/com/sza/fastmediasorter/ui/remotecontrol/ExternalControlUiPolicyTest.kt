package com.sza.fastmediasorter.ui.remotecontrol

import com.sza.fastmediasorter.domain.model.ExchangeSealState
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.remotecontrol.RemoteConfirm
import com.sza.fastmediasorter.domain.remotecontrol.RemoteRiskClass
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbSpec
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTransport
import com.sza.fastmediasorter.testing.createSftpRendezvousDevice
import com.sza.fastmediasorter.ui.remotecontrol.helpers.ExternalControlUiPolicy
import com.sza.fastmediasorter.ui.remotecontrol.helpers.RemoteControlController
import com.sza.fastmediasorter.ui.remotecontrol.helpers.RemoteControlTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExternalControlUiPolicyTest {

    @Test
    fun `isTargetPickable requires trusted seal and online server or Drive transport`() {
        assertTrue(ExternalControlUiPolicy.isTargetPickable(target("t1", "PC", online = true, RemoteTransport.SERVER)))
        assertFalse(
            ExternalControlUiPolicy.isTargetPickable(target("t2", "PC", online = false, RemoteTransport.SERVER)),
        )
        assertTrue(ExternalControlUiPolicy.isTargetPickable(target("t3", "PC", online = false, RemoteTransport.VIA_GD)))
        assertFalse(
            ExternalControlUiPolicy.isTargetPickable(
                RemoteControlTarget(
                    entryIdentity = "acc",
                    device = device("t4", "Changed", online = true),
                    sealState = ExchangeSealState.KEY_CHANGED,
                    transport = RemoteTransport.SERVER,
                ),
            ),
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
    fun `sortTargets places pickable devices first and unreachable devices last`() {
        val offlineServer = target("id-1", "Alpha PC", online = false, transport = RemoteTransport.SERVER)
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
            listOf(offlineServer, onlineZeta, onlineBetaWin, onlineBetaCyr),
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
    fun `sortControllers keeps both carriers of the same device and orders server before Drive`() {
        val driveEntry = RemoteControlController(device("c1", "Laptop", online = true), RemoteTransport.VIA_GD)
        val serverEntry = RemoteControlController(device("c1", "Laptop", online = true), RemoteTransport.SERVER)
        val offlineEntry = RemoteControlController(device("c2", "Alpha", online = false), RemoteTransport.VIA_GD)

        val sorted = ExternalControlUiPolicy.sortControllers(listOf(offlineEntry, driveEntry, serverEntry))

        assertEquals(
            listOf(RemoteTransport.SERVER, RemoteTransport.VIA_GD, RemoteTransport.VIA_GD),
            sorted.map { it.transport },
        )
        assertEquals(listOf("c1", "c1", "c2"), sorted.map { it.device.deviceId })
    }

    private fun device(
        id: String,
        name: String,
        product: String = "fms-android",
        online: Boolean = true,
    ): SftpRendezvousDevice = createSftpRendezvousDevice(
        deviceId = id,
        deviceName = name,
        product = product,
        online = online,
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
}
