package com.sza.fastmediasorter.data.cloud

import com.sza.core.exchange.circle.CircleLink
import com.sza.core.exchange.circle.CircleMembershipState
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.model.transfer.CrossDevicePacketEntry
import com.sza.fastmediasorter.domain.model.transfer.DriveCirclePackets
import com.sza.fastmediasorter.domain.model.transfer.DriveCommandParty
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Unit tests for [NoOpDriveCircleCarrier] (`foss` flavor without `SRC_CLOUD_SDK`). */
class NoOpDriveCircleCarrierTest {

    private val carrier = NoOpDriveCircleCarrier()
    private val sender = DriveCommandParty("dev-a", "A")
    private val target = DriveCommandParty("dev-b", "B")

    @Test
    fun `foss no-op carrier reports unavailable and refuses all operations`() = runTest {
        val device = SftpRendezvousDevice(
            deviceId = "dev-a",
            deviceName = "Phone",
            product = SftpRendezvousDevice.PRODUCT_FMS_ANDROID,
            productVersion = null,
            platform = SftpRendezvousDevice.PLATFORM_ANDROID,
            roles = emptyList(),
            presence = SftpRendezvousDevice.PRESENCE_ONLINE,
            updatedAtMs = 0L,
            writtenAtMs = 0L,
            ttlSeconds = 60L,
        )
        val link = CircleLink("lid", "ls", "inv", "ik", 1_800_000_000L, null, null, null, null, true)
        val entry = CrossDevicePacketEntry(
            DriveCirclePackets.joinRequest("p1", 0L, sender, target, "lid", "prf"),
            "f1",
            0L,
        )

        assertFalse(carrier.isAvailable)
        assertNull(carrier.buildSelfCircleRecord("dev-a"))
        assertFalse(carrier.verifyDeviceRecord(CircleMembershipState.strict(), device))
        assertTrue(
            carrier.publishJoinRequest("p1", sender, target, "lid", "prf", 0L)
                .exceptionOrNull() is UnsupportedOperationException,
        )
        assertTrue(
            carrier.publishJoinBox("p2", sender, target, "lid", "{}", 0L)
                .exceptionOrNull() is UnsupportedOperationException,
        )
        assertTrue(
            carrier.publishSecretBox("p3", sender, target, "2", 2L, "{}", 0L)
                .exceptionOrNull() is UnsupportedOperationException,
        )
        assertTrue(carrier.listCirclePackets().exceptionOrNull() is UnsupportedOperationException)
        assertTrue(carrier.openJoinBox(link, entry, "dev-b", 0L).exceptionOrNull() is UnsupportedOperationException)
        assertTrue(
            carrier.processSecretBoxes("dev-b", listOf(entry), 0L)
                .exceptionOrNull() is UnsupportedOperationException,
        )
    }
}
