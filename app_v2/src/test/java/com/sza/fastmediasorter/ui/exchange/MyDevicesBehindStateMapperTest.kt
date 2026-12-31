package com.sza.fastmediasorter.ui.exchange

import com.sza.core.exchange.circle.CircleCrypto
import com.sza.core.exchange.circle.CircleIdentity
import com.sza.core.exchange.circle.CircleMembershipState
import com.sza.core.exchange.directory.DeviceExchangeCircleRecord
import com.sza.core.exchange.e2e.E2eDeviceKey
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.MyDevicesDirectorySnapshot
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.usecase.exchange.ManagePersonalDevicesUseCase
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Verifies `DEVICE-EXCHANGE` 1.57 items `JW` and `JZ` relink notice rules in [ManagePersonalDevicesUseCase]. */
class MyDevicesBehindStateMapperTest {

    private val entry = DeviceExchangeAccountEntry(
        host = "exchange.example.test",
        port = 8443,
        login = "alice",
        deviceId = "self-device-id-000001",
        pinnedCertificate = null,
        publicEndpoint = "exchange.example.test:8443",
        features = listOf(DeviceExchangeAccountEntry.FEATURE_SEALED, DeviceExchangeAccountEntry.FEATURE_CIRCLE),
        accountKind = DeviceExchangeAccountEntry.ACCOUNT_KIND_MEMBER,
    )
    private val scopeBytes = CircleCrypto.serverScope("exchange.example.test:8443", "alice")

    @Test
    fun currentMemberWithAllPeersOnLowerEpochShowsNoRelinkNotice() {
        val epoch1 = CircleMembershipState.bootstrap().identity!!
        val epoch2 = CircleIdentity(epoch1.circleId, epoch1.secret, EPOCH_TWO)
        val state = CircleMembershipState.strict().link(epoch2, emptyMap())
        val peerKey = E2eDeviceKey.generate()
        val lowerPeer = device(
            id = "lower-epoch-peer-001",
            name = "OldPhone",
            key = peerKey,
            capabilities = listOf(
                SftpRendezvousDevice.CAPABILITY_E2E_V1,
                SftpRendezvousDevice.CAPABILITY_CIRCLE_V1,
            ),
            circle = CircleCrypto.record(epoch1, scopeBytes, "lower-epoch-peer-001", peerKey.publicKey),
        )

        val ui = ManagePersonalDevicesUseCase.mapPersonalState(
            entries = listOf(entry),
            circleStatesByDeviceId = mapOf(entry.deviceId to state),
            directoriesByIdentity = mapOf(entry.identity to MyDevicesDirectorySnapshot(listOf(lowerPeer), emptySet())),
            recentLog = emptyList(),
            scopeProvider = { scopeBytes },
            nowMs = BASE_NOW_MS,
        )

        assertFalse(ui.showDroppedOutNotice)
        assertFalse(ui.isBehindCircle)
    }

    @Test
    fun olderBuildWithoutCircleV1ShowsUpdateDeviceAndNoRelinkNotice() {
        val state = CircleMembershipState.bootstrap()
        val identity = state.identity!!
        val peerKey = E2eDeviceKey.generate()
        val olderPeer = device(
            id = "older-build-peer-001",
            name = "OldPC",
            key = peerKey,
            capabilities = listOf(SftpRendezvousDevice.CAPABILITY_E2E_V1),
            circle = CircleCrypto.record(identity, scopeBytes, "older-build-peer-001", peerKey.publicKey),
        )

        val ui = ManagePersonalDevicesUseCase.mapPersonalState(
            entries = listOf(entry),
            circleStatesByDeviceId = mapOf(entry.deviceId to state),
            directoriesByIdentity = mapOf(entry.identity to MyDevicesDirectorySnapshot(listOf(olderPeer), emptySet())),
            recentLog = emptyList(),
            scopeProvider = { scopeBytes },
            nowMs = BASE_NOW_MS,
        )

        assertFalse(ui.showDroppedOutNotice)
        assertFalse(ui.isBehindCircle)
        assertTrue(ui.legacyDevices.any { it.deviceId == olderPeer.deviceId && it.needsProgramUpdate })
    }

    private fun device(
        id: String,
        name: String,
        key: E2eDeviceKey,
        capabilities: List<String>,
        circle: DeviceExchangeCircleRecord?,
    ) = SftpRendezvousDevice(
        deviceId = id,
        deviceName = name,
        product = "fms-windows",
        productVersion = "1.0",
        platform = "windows",
        roles = emptyList(),
        presence = SftpRendezvousDevice.PRESENCE_ONLINE,
        updatedAtMs = BASE_NOW_MS,
        writtenAtMs = BASE_NOW_MS,
        ttlSeconds = 600L,
        capabilities = capabilities,
        e2eKem = key.kem,
        lastSeenMs = BASE_NOW_MS,
        circle = circle,
    )

    private companion object {
        const val BASE_NOW_MS = 1_760_000_000_000L
        const val EPOCH_TWO = 2L
    }
}
