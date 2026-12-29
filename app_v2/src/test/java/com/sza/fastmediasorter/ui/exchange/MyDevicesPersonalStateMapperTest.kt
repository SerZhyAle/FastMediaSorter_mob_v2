package com.sza.fastmediasorter.ui.exchange

import com.sza.core.exchange.circle.CircleCrypto
import com.sza.core.exchange.circle.CircleMembershipState
import com.sza.core.exchange.circle.CircleMode
import com.sza.fastmediasorter.data.security.e2e.E2eDeviceKey
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.MyDevicesDirectorySnapshot
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandAnswer
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandLogEntry
import com.sza.fastmediasorter.domain.usecase.exchange.ManagePersonalDevicesUseCase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MyDevicesPersonalStateMapperTest {

    private val entry = DeviceExchangeAccountEntry(
        host = "exchange.example.test",
        port = 8443,
        login = "owner",
        deviceId = "self-device-id-0000001",
        pinnedCertificate = null,
        publicEndpoint = "exchange.example.test:8443",
        features = listOf(
            DeviceExchangeAccountEntry.FEATURE_SEALED,
            DeviceExchangeAccountEntry.FEATURE_CIRCLE,
            DeviceExchangeAccountEntry.FEATURE_COMMAND,
        ),
        accountKind = DeviceExchangeAccountEntry.ACCOUNT_KIND_MEMBER,
    )

    private val scopeBytes = CircleCrypto.serverScope("exchange.example.test:8443", "owner")

    @Test
    fun mapsVerifiedLinkedDevicesWithOneBasedIndexAndStorageGating() {
        val state = CircleMembershipState.bootstrap()
        val identity = state.identity!!
        val peer1Key = E2eDeviceKey.generate()
        val peer2Key = E2eDeviceKey.generate()

        val peer1 = device(
            id = "peer-device-id-0000001",
            name = "Work Laptop",
            key = peer1Key,
            roles = listOf(SftpRendezvousDevice.ROLE_RESOURCE_PRODUCER),
            capabilities = listOf(
                SftpRendezvousDevice.CAPABILITY_E2E_V1,
                SftpRendezvousDevice.CAPABILITY_CIRCLE_V1,
                SftpRendezvousDevice.CAPABILITY_COMMAND_V1,
            ),
            circle = CircleCrypto.record(identity, scopeBytes, "peer-device-id-0000001", peer1Key.publicKey),
        )
        val peer2 = device(
            id = "peer-device-id-0000002",
            name = "Living Room TV",
            key = peer2Key,
            roles = listOf(SftpRendezvousDevice.ROLE_RECEIVER),
            capabilities = listOf(
                SftpRendezvousDevice.CAPABILITY_E2E_V1,
                SftpRendezvousDevice.CAPABILITY_CIRCLE_V1,
            ),
            circle = CircleCrypto.record(identity, scopeBytes, "peer-device-id-0000002", peer2Key.publicKey),
        )
        val legacyPeer = device(
            id = "legacy-device-id-00001",
            name = "Old Tablet",
            key = E2eDeviceKey.generate(),
            roles = listOf(SftpRendezvousDevice.ROLE_RESOURCE_PRODUCER),
            capabilities = listOf(SftpRendezvousDevice.CAPABILITY_E2E_V1),
            circle = null,
        )

        val dir = MyDevicesDirectorySnapshot(
            devices = listOf(peer1, peer2, legacyPeer),
            resourceDeviceIds = emptySet(),
        )
        val ui = ManagePersonalDevicesUseCase.mapPersonalState(
            entries = listOf(entry),
            circleStatesByDeviceId = mapOf(entry.deviceId to state),
            directoriesByIdentity = mapOf(entry.identity to dir),
            recentLog = emptyList(),
            scopeProvider = { scopeBytes },
        )

        assertTrue(ui.isPersonalMode)
        assertFalse(ui.showEmptyState)
        assertFalse(ui.showUpgradeOffer)
        assertFalse(ui.showServerUpdateNotice)
        assertEquals(2, ui.linkedDevices.size)
        assertEquals(1, ui.linkedDevices[0].oneBasedIndex)
        assertEquals("Work Laptop", ui.linkedDevices[0].deviceName)
        assertTrue(ui.linkedDevices[0].offersStorage)
        assertEquals(2, ui.linkedDevices[1].oneBasedIndex)
        assertEquals("Living Room TV", ui.linkedDevices[1].deviceName)
        assertFalse(ui.linkedDevices[1].offersStorage)

        assertEquals(1, ui.legacyDevices.size)
        assertTrue(ui.legacyDevices[0].needsProgramUpdate)
        assertFalse(ui.legacyDevices[0].offersStorage)
    }

    @Test
    fun resourceRecordMarksPeerAsOfferingStorageEvenWithoutProducerRole() {
        val state = CircleMembershipState.bootstrap()
        val identity = state.identity!!
        val peerKey = E2eDeviceKey.generate()
        val peer = device(
            id = "peer-device-id-0000003",
            name = "Media PC",
            key = peerKey,
            roles = emptyList(),
            capabilities = listOf(
                SftpRendezvousDevice.CAPABILITY_E2E_V1,
                SftpRendezvousDevice.CAPABILITY_CIRCLE_V1,
            ),
            circle = CircleCrypto.record(identity, scopeBytes, "peer-device-id-0000003", peerKey.publicKey),
        )
        val dir = MyDevicesDirectorySnapshot(listOf(peer), setOf(peer.deviceId))
        val ui = ManagePersonalDevicesUseCase.mapPersonalState(
            entries = listOf(entry),
            circleStatesByDeviceId = mapOf(entry.deviceId to state),
            directoriesByIdentity = mapOf(entry.identity to dir),
            recentLog = emptyList(),
            scopeProvider = { scopeBytes },
        )

        assertEquals(1, ui.linkedDevices.size)
        assertTrue(ui.linkedDevices.first().offersStorage)
    }

    @Test
    fun strictAccountShowsUpgradeOfferAndEmptyState() {
        val strictState = CircleMembershipState.strict()
        val ui = ManagePersonalDevicesUseCase.mapPersonalState(
            entries = listOf(entry),
            circleStatesByDeviceId = mapOf(entry.deviceId to strictState),
            directoriesByIdentity = emptyMap(),
            recentLog = emptyList(),
            scopeProvider = { scopeBytes },
        )

        assertFalse(ui.isPersonalMode)
        assertTrue(ui.showUpgradeOffer)
        assertTrue(ui.showEmptyState)
        assertFalse(ui.showServerUpdateNotice)
    }

    @Test
    fun serverWithoutCircleFeatureShowsServerUpdateNoticeAndNoUpgradeOffer() {
        val oldServerEntry = entry.copy(features = listOf(DeviceExchangeAccountEntry.FEATURE_SEALED))
        val ui = ManagePersonalDevicesUseCase.mapPersonalState(
            entries = listOf(oldServerEntry),
            circleStatesByDeviceId = mapOf(oldServerEntry.deviceId to CircleMembershipState.strict()),
            directoriesByIdentity = emptyMap(),
            recentLog = emptyList(),
            scopeProvider = { scopeBytes },
        )

        assertTrue(ui.showServerUpdateNotice)
        assertFalse(ui.showUpgradeOffer)
    }

    @Test
    fun recentRequestsKeepsLatestTwentyNewestFirst() {
        val log = (1..25).map { idx ->
            RemoteCommandLogEntry(
                timeMillis = idx * 1_000L,
                controllerName = "Laptop",
                deviceId = "peer-1",
                verified = true,
                verb = "status",
                riskClass = null,
                status = RemoteCommandAnswer.STATUS_DONE,
                reason = null,
            )
        }
        val ui = ManagePersonalDevicesUseCase.mapPersonalState(
            entries = listOf(entry),
            circleStatesByDeviceId = mapOf(entry.deviceId to CircleMembershipState.strict()),
            directoriesByIdentity = emptyMap(),
            recentLog = log,
            scopeProvider = { scopeBytes },
        )

        assertEquals(20, ui.recentRequests.size)
        assertEquals(25_000L, ui.recentRequests.first().timeMillis)
        assertEquals(6_000L, ui.recentRequests.last().timeMillis)
        assertEquals(CircleMode.STRICT, CircleMembershipState.strict().mode)
    }

    private fun device(
        id: String,
        name: String,
        key: E2eDeviceKey,
        roles: List<String>,
        capabilities: List<String>,
        circle: com.sza.core.exchange.directory.DeviceExchangeCircleRecord?,
    ) = SftpRendezvousDevice(
        deviceId = id,
        deviceName = name,
        product = "fms-windows",
        productVersion = "1.0",
        platform = "windows",
        roles = roles,
        presence = SftpRendezvousDevice.PRESENCE_ONLINE,
        updatedAtMs = 1_000L,
        writtenAtMs = 1_000L,
        ttlSeconds = 600L,
        capabilities = capabilities,
        e2eKem = key.kem,
        lastSeenMs = 1_000L,
        circle = circle,
    )
}
