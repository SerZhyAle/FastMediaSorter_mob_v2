package com.sza.fastmediasorter.data.transfer.drive

import com.sza.core.exchange.circle.CircleMembershipState
import com.sza.fastmediasorter.data.cloud.DriveCircleCarrier
import com.sza.fastmediasorter.data.cloud.DriveCircleSecretBatchOutcome
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.model.transfer.CrossDevicePacketEntry
import com.sza.fastmediasorter.domain.model.transfer.CrossDevicePacketManifest
import com.sza.fastmediasorter.domain.model.transfer.CrossDevicePayloadKind
import com.sza.fastmediasorter.domain.model.transfer.CrossDeviceQueueSnapshot
import com.sza.fastmediasorter.domain.port.LocalDeviceIdentity
import com.sza.fastmediasorter.domain.port.LocalDeviceIdentitySource
import com.sza.fastmediasorter.domain.transfer.CrossDeviceTransferRepository
import com.sza.fastmediasorter.domain.transfer.OwnDriveDevices
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertTrue
import org.junit.Test

/** Verifies `CIRCLE_SECRET_BOX` rotation packets are processed before request/command dispatch. */
class DriveChannelPollCycleTest {

    private val repository = mockk<CrossDeviceTransferRepository>()
    private val responder = mockk<DriveChannelResponder>(relaxed = true)
    private val clipboard = mockk<DriveClipboardChannel>(relaxed = true)
    private val commands = mockk<DriveCommandIntake>(relaxed = true)
    private val circleCarrier = mockk<DriveCircleCarrier>()
    private val driveDevices = mockk<OwnDriveDevices>()
    private val identity = mockk<LocalDeviceIdentitySource>()

    private val self = LocalDeviceIdentity(deviceId = SELF_DEVICE_ID, displayName = "Phone")

    private fun cycle() = DriveChannelPollCycle(
        repository = repository,
        responder = responder,
        clipboard = clipboard,
        commands = commands,
        circleCarrier = circleCarrier,
        driveDevices = driveDevices,
        identity = identity,
    )

    private fun entry(id: String, kind: CrossDevicePayloadKind): CrossDevicePacketEntry = CrossDevicePacketEntry(
        manifest = CrossDevicePacketManifest(
            packetId = id,
            createdAtEpochMs = NOW_MS,
            senderDeviceName = "PC",
            targetDeviceName = "Phone",
            payloadKind = kind,
            fileNames = emptyList(),
            totalSizeBytes = 0L,
            schemaVersion = CrossDevicePacketManifest.SCHEMA_V2,
            senderDeviceId = PEER_DEVICE_ID,
            targetDeviceId = SELF_DEVICE_ID,
        ),
        folderId = "folder-$id",
        createdTimeMs = NOW_MS,
    )

    @Test
    fun `processes circle secret boxes before dispatching commands`() = runTest {
        val secretEntry = entry("secret-1", CrossDevicePayloadKind.CIRCLE_SECRET_BOX)
        val commandEntry = entry("cmd-1", CrossDevicePayloadKind.COMMAND_REQUEST)
        val snapshot = CrossDeviceQueueSnapshot(
            entries = listOf(commandEntry, secretEntry),
            abandonedFolderIds = emptyList(),
            serverNowMs = SERVER_NOW_MS,
        )
        val peerDevice = SftpRendezvousDevice(
            deviceId = PEER_DEVICE_ID,
            deviceName = "PC",
            product = SftpRendezvousDevice.PRODUCT_FMS_ANDROID,
            productVersion = null,
            platform = SftpRendezvousDevice.PLATFORM_ANDROID,
            roles = emptyList(),
            presence = SftpRendezvousDevice.PRESENCE_ONLINE,
            updatedAtMs = NOW_MS,
            writtenAtMs = NOW_MS,
            ttlSeconds = 60L,
        )
        val directory = listOf(peerDevice)
        coEvery { identity.current() } returns self
        coEvery { repository.listQueue() } returns Result.success(snapshot)
        coEvery { repository.purgeExpired(snapshot) } returns Result.success(0)
        every { circleCarrier.isAvailable } returns true
        coEvery { driveDevices.records() } returns Result.success(directory)
        coEvery {
            circleCarrier.processSecretBoxes(SELF_DEVICE_ID, listOf(secretEntry), SERVER_NOW_MS, directory)
        } returns Result.success(
            DriveCircleSecretBatchOutcome(
                state = CircleMembershipState.strict(),
                adoptedCount = 1,
                keptCurrentCount = 0,
                rejectedCount = 0,
                deletedPacketIds = listOf("secret-1"),
            ),
        )

        val result = cycle().run()

        assertTrue(result.isSuccess)
        coVerifyOrder {
            driveDevices.records()
            circleCarrier.processSecretBoxes(SELF_DEVICE_ID, listOf(secretEntry), SERVER_NOW_MS, directory)
            commands.handle(commandEntry, self, SERVER_NOW_MS)
        }
    }

    @Test
    fun `skips circle secret boxes when carrier is unavailable`() = runTest {
        val secretEntry = entry("secret-1", CrossDevicePayloadKind.CIRCLE_SECRET_BOX)
        val snapshot = CrossDeviceQueueSnapshot(
            entries = listOf(secretEntry),
            abandonedFolderIds = emptyList(),
            serverNowMs = SERVER_NOW_MS,
        )
        coEvery { identity.current() } returns self
        coEvery { repository.listQueue() } returns Result.success(snapshot)
        coEvery { repository.purgeExpired(snapshot) } returns Result.success(0)
        every { circleCarrier.isAvailable } returns false

        val result = cycle().run()

        assertTrue(result.isSuccess)
        coVerify(exactly = 0) { driveDevices.records() }
        coVerify(exactly = 0) { circleCarrier.processSecretBoxes(any(), any(), any(), any()) }
    }

    @Test
    fun `skips circle secret box call when snapshot has none`() = runTest {
        val commandEntry = entry("cmd-1", CrossDevicePayloadKind.COMMAND_REQUEST)
        val snapshot = CrossDeviceQueueSnapshot(
            entries = listOf(commandEntry),
            abandonedFolderIds = emptyList(),
            serverNowMs = SERVER_NOW_MS,
        )
        coEvery { identity.current() } returns self
        coEvery { repository.listQueue() } returns Result.success(snapshot)
        coEvery { repository.purgeExpired(snapshot) } returns Result.success(0)
        every { circleCarrier.isAvailable } returns true

        val result = cycle().run()

        assertTrue(result.isSuccess)
        coVerify(exactly = 0) { driveDevices.records() }
        coVerify(exactly = 0) { circleCarrier.processSecretBoxes(any(), any(), any(), any()) }
        coVerify(exactly = 1) { commands.handle(commandEntry, self, SERVER_NOW_MS) }
    }

    private companion object {
        const val SELF_DEVICE_ID = "dev-phone"
        const val PEER_DEVICE_ID = "dev-pc"
        const val NOW_MS = 1_700_000_000_000L
        const val SERVER_NOW_MS = 1_700_000_005_000L
    }
}
