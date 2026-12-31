package com.sza.fastmediasorter.ui.exchange

import com.sza.core.exchange.circle.CircleCrypto
import com.sza.core.exchange.circle.CircleMembershipState
import com.sza.core.exchange.directory.DeviceExchangeCircleRecord
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeDirectory
import com.sza.fastmediasorter.data.security.e2e.E2eDeviceKey
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.MyDevicesDirectorySnapshot
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.model.SftpRendezvousDriveMetadata
import com.sza.fastmediasorter.domain.model.SftpRendezvousResource
import com.sza.fastmediasorter.domain.usecase.exchange.ManagePersonalDevicesUseCase
import com.sza.fastmediasorter.domain.usecase.exchange.toMyDevicesSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class MyDevicesPersonalStateStorageTest {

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
    fun producerRoleWithoutPublishedResourcesDoesNotOfferStorage() {
        val state = CircleMembershipState.bootstrap()
        val identity = state.identity!!
        val peerKey = E2eDeviceKey.generate()
        val peer = device(
            id = "peer-no-share-000001",
            name = "Galaxy S21+",
            key = peerKey,
            circle = CircleCrypto.record(identity, scopeBytes, "peer-no-share-000001", peerKey.publicKey),
        )

        val ui = mapWithSnapshot(state, MyDevicesDirectorySnapshot(listOf(peer), emptySet()))

        val row = ui.linkedDevices.single()
        val card = ui.linkedComputers.single()
        assertFalse(row.offersStorage)
        assertEquals(0, row.driveCount)
        assertEquals(0, card.driveCount)
        assertNull(card.primaryStorageProgram)
    }

    @Test
    fun closingLastPublishedResourceRemovesStorageOfferOnNextSnapshot() {
        val state = CircleMembershipState.bootstrap()
        val identity = state.identity!!
        val peerKey = E2eDeviceKey.generate()
        val peer = device(
            id = "peer-closing-0000001",
            name = "Galaxy S21+",
            key = peerKey,
            circle = CircleCrypto.record(identity, scopeBytes, "peer-closing-0000001", peerKey.publicKey),
        )

        val withShare = mapWithSnapshot(
            state,
            MyDevicesDirectorySnapshot(
                devices = listOf(peer),
                resourceDeviceIds = setOf(peer.deviceId),
                resourceCountsByDeviceId = mapOf(peer.deviceId to 1),
            ),
        )
        assertNotNull(withShare.linkedComputers.single().primaryStorageProgram)
        assertEquals(1, withShare.linkedComputers.single().driveCount)

        val afterClose = mapWithSnapshot(
            state,
            MyDevicesDirectorySnapshot(
                devices = listOf(peer),
                resourceDeviceIds = emptySet(),
                resourceCountsByDeviceId = emptyMap(),
            ),
        )
        assertFalse(afterClose.linkedDevices.single().offersStorage)
        assertEquals(0, afterClose.linkedComputers.single().driveCount)
        assertNull(afterClose.linkedComputers.single().primaryStorageProgram)
    }

    @Test
    fun drivesAndFoldersAreCountedSeparatelyAcrossSnapshotAndPersonalState() {
        val state = CircleMembershipState.bootstrap()
        val identity = state.identity!!
        val markKey = E2eDeviceKey.generate()
        val mediaKey = E2eDeviceKey.generate()
        val mark = device(
            id = "mark-device-00000001",
            name = "MARK",
            key = markKey,
            circle = CircleCrypto.record(identity, scopeBytes, "mark-device-00000001", markKey.publicKey),
        ).copy(product = "fms-windows", platform = "windows")
        val media = device(
            id = "media-device-0000001",
            name = "SZAMEDIA",
            key = mediaKey,
            circle = CircleCrypto.record(identity, scopeBytes, "media-device-0000001", mediaKey.publicKey),
        ).copy(product = "fms-windows", platform = "windows")
        val driveMeta = SftpRendezvousDriveMetadata(
            letter = "D",
            driveType = SftpRendezvousDriveMetadata.DRIVE_TYPE_FIXED,
        )
        val resources = listOf(
            share("m1", mark.deviceId, "Photos", null),
            share("m2", mark.deviceId, "Music", null),
            share("m3", mark.deviceId, "Video", null),
            share("s1", media.deviceId, "D", driveMeta),
            share("s2", media.deviceId, "E", driveMeta.copy(letter = "E")),
            share("s3", media.deviceId, "F", driveMeta.copy(letter = "F")),
            share("s4", media.deviceId, "G", driveMeta.copy(letter = "G")),
            share("s5", media.deviceId, "photos", null),
            share("s6", media.deviceId, "mp3", null),
            share("s7", media.deviceId, "apeflac", null),
            share("s8", media.deviceId, "PHOTO", null),
        )
        val snapshot = DeviceExchangeDirectory(
            revision = 1L,
            devices = listOf(mark, media),
            resources = resources,
            broadcasts = emptyList(),
        ).toMyDevicesSnapshot()

        val ui = mapWithSnapshot(state, snapshot)
        val cardsByName = ui.linkedComputers.associateBy { it.computerName }

        assertEquals(0, cardsByName.getValue("MARK").driveCount)
        assertEquals(3, cardsByName.getValue("MARK").folderCount)
        assertEquals(4, cardsByName.getValue("SZAMEDIA").driveCount)
        assertEquals(4, cardsByName.getValue("SZAMEDIA").folderCount)
    }

    private fun share(
        id: String,
        deviceId: String,
        name: String,
        drive: SftpRendezvousDriveMetadata?,
    ) = SftpRendezvousResource(
        resourceId = id,
        deviceId = deviceId,
        kind = SftpRendezvousResource.KIND_SFTP_SHARE,
        name = name,
        descriptor = null,
        updatedAtMs = BASE_NOW_MS,
        writtenAtMs = BASE_NOW_MS,
        ttlSeconds = 600L,
        drive = drive,
    )

    private fun mapWithSnapshot(
        state: CircleMembershipState,
        snapshot: MyDevicesDirectorySnapshot,
    ) = ManagePersonalDevicesUseCase.mapPersonalState(
        entries = listOf(entry),
        circleStatesByDeviceId = mapOf(entry.deviceId to state),
        directoriesByIdentity = mapOf(entry.identity to snapshot),
        recentLog = emptyList(),
        scopeProvider = { scopeBytes },
        nowMs = BASE_NOW_MS,
    )

    private fun device(
        id: String,
        name: String,
        key: E2eDeviceKey,
        circle: DeviceExchangeCircleRecord,
    ) = SftpRendezvousDevice(
        deviceId = id,
        deviceName = name,
        product = "fms-android",
        productVersion = "1.0",
        platform = "android",
        roles = listOf(SftpRendezvousDevice.ROLE_RESOURCE_PRODUCER),
        presence = SftpRendezvousDevice.PRESENCE_ONLINE,
        updatedAtMs = BASE_NOW_MS,
        writtenAtMs = BASE_NOW_MS,
        ttlSeconds = 600L,
        capabilities = listOf(
            SftpRendezvousDevice.CAPABILITY_E2E_V1,
            SftpRendezvousDevice.CAPABILITY_CIRCLE_V1,
            SftpRendezvousDevice.CAPABILITY_COMMAND_V1,
        ),
        e2eKem = key.kem,
        lastSeenMs = BASE_NOW_MS,
        circle = circle,
    )

    private companion object {
        const val BASE_NOW_MS = 1_760_000_000_000L
    }
}
