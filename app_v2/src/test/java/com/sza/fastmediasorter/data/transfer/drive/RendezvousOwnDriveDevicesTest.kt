package com.sza.fastmediasorter.data.transfer.drive

import com.sza.fastmediasorter.data.cloud.GoogleDriveSftpRendezvousDataSource
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.port.LocalDeviceIdentity
import com.sza.fastmediasorter.domain.port.LocalDeviceIdentitySource
import com.sza.fastmediasorter.domain.transfer.OwnDriveDevice
import com.sza.fastmediasorter.domain.transfer.OwnDriveDevices
import com.sza.fastmediasorter.domain.usecase.transfer.GetOwnDriveDevicesUseCase
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** S4231: the targets of a send via Google Drive - every own device record but this device's. */
class RendezvousOwnDriveDevicesTest {

    @Test
    fun `this device is never offered as a target`() = runTest {
        val records = mockk<GoogleDriveSftpRendezvousDataSource>()
        val identity = mockk<LocalDeviceIdentitySource>()
        coEvery { identity.current() } returns LocalDeviceIdentity("dev-self", "Phone")
        coEvery { records.snapshot() } returns Result.success(
            GoogleDriveSftpRendezvousDataSource.Snapshot(
                devices = listOf(entry("dev-self", "Phone", SEEN_OLD), entry("dev-tv", "TV", SEEN_NEW)),
                resources = emptyList(),
                requests = emptyList()
            )
        )

        val devices = RendezvousOwnDriveDevices(records, identity).list().getOrThrow()

        assertEquals(listOf(OwnDriveDevice("dev-tv", "TV", SEEN_NEW)), devices)
    }

    @Test
    fun `the most recently seen device comes first`() = runTest {
        val port = mockk<OwnDriveDevices>()
        coEvery { port.list() } returns Result.success(
            listOf(
                OwnDriveDevice("a", "A", SEEN_OLD),
                OwnDriveDevice("b", "B", SEEN_NEW),
                OwnDriveDevice("c", "C", null)
            )
        )

        val ordered = GetOwnDriveDevicesUseCase(port).invoke().getOrThrow()

        assertEquals(listOf("b", "a", "c"), ordered.map { it.deviceId })
    }

    @Test
    fun `records with and without the command members list alike`() = runTest {
        val records = mockk<GoogleDriveSftpRendezvousDataSource>()
        val identity = mockk<LocalDeviceIdentitySource>()
        coEvery { identity.current() } returns LocalDeviceIdentity("dev-self", "Phone")
        coEvery { records.snapshot() } returns Result.success(
            GoogleDriveSftpRendezvousDataSource.Snapshot(
                devices = listOf(
                    entry("dev-tv", "TV", SEEN_OLD),
                    entry(
                        "dev-pc",
                        "PC",
                        SEEN_NEW,
                        capabilities = listOf(
                            SftpRendezvousDevice.CAPABILITY_E2E_V1,
                            SftpRendezvousDevice.CAPABILITY_COMMAND_V1
                        ),
                        e2eKem = COMMAND_KEM
                    )
                ),
                resources = emptyList(),
                requests = emptyList()
            )
        )

        // Item HI's members are additive: an old-shape record is still listed; a capability means what a
        // controller decides it means, never what the listing decides. The port keeps the snapshot's
        // order - recency ordering is GetOwnDriveDevicesUseCase's, pinned by the test above.
        val devices = RendezvousOwnDriveDevices(records, identity).list().getOrThrow()

        assertEquals(
            listOf(OwnDriveDevice("dev-tv", "TV", SEEN_OLD), OwnDriveDevice("dev-pc", "PC", SEEN_NEW)),
            devices
        )
    }

    private fun entry(
        id: String,
        name: String,
        seen: Long,
        capabilities: List<String> = emptyList(),
        e2eKem: String? = null
    ): GoogleDriveSftpRendezvousDataSource.Entry<SftpRendezvousDevice> {
        val record = mockk<SftpRendezvousDevice>(relaxed = true)
        every { record.deviceId } returns id
        every { record.deviceName } returns name
        every { record.capabilities } returns capabilities
        every { record.e2eKem } returns e2eKem
        return GoogleDriveSftpRendezvousDataSource.Entry("file-$id", "fmsx-device-$id.json", seen, record)
    }

    private companion object {
        const val SEEN_OLD = 1_000L
        const val SEEN_NEW = 2_000L
        const val COMMAND_KEM =
            "BMHBNOi24fTvs6FVK82lwF9b1Kmd1yjW_czRpmXYba0FIgE5tdQz6-ECIg4o1ZsDxuymoQC3aCvBDvmY6UO4iZw"
    }
}
