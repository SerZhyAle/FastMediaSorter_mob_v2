package com.sza.fastmediasorter.data.cloud

import com.sza.core.exchange.circle.CircleJoined
import com.sza.core.exchange.circle.CircleLink
import com.sza.core.exchange.circle.CircleMembershipState
import com.sza.core.exchange.directory.DeviceExchangeCircleRecord
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.model.transfer.CrossDevicePacketEntry
import com.sza.fastmediasorter.domain.model.transfer.CrossDevicePacketManifest
import com.sza.fastmediasorter.domain.model.transfer.DriveCommandParty
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Inert [DriveCircleCarrier] for flavors built without the cloud SDK (`foss`, `SRC_CLOUD_SDK` absent).
 *
 * Refuses every Drive circle operation without linking Google Play Services or Drive auth SDKs.
 */
@Singleton
class NoOpDriveCircleCarrier @Inject constructor() : DriveCircleCarrier {

    override val isAvailable: Boolean = false

    override suspend fun buildSelfCircleRecord(deviceId: String): DeviceExchangeCircleRecord? = null

    override fun verifyDeviceRecord(state: CircleMembershipState, device: SftpRendezvousDevice): Boolean = false

    @Suppress("LongParameterList")
    override suspend fun publishJoinRequest(
        packetId: String,
        sender: DriveCommandParty,
        target: DriveCommandParty,
        linkId: String,
        proof: String,
        nowMs: Long,
    ): Result<CrossDevicePacketManifest> = unavailable()

    @Suppress("LongParameterList")
    override suspend fun publishJoinBox(
        packetId: String,
        sender: DriveCommandParty,
        target: DriveCommandParty,
        contextRef: String,
        boxJson: String,
        nowMs: Long,
    ): Result<CrossDevicePacketManifest> = unavailable()

    @Suppress("LongParameterList")
    override suspend fun publishSecretBox(
        packetId: String,
        sender: DriveCommandParty,
        target: DriveCommandParty,
        contextRef: String,
        epoch: Long,
        boxJson: String,
        nowMs: Long,
    ): Result<CrossDevicePacketManifest> = unavailable()

    override suspend fun listCirclePackets(): Result<DriveCirclePacketBatch> = unavailable()

    override suspend fun openJoinBox(
        link: CircleLink,
        entry: CrossDevicePacketEntry,
        selfDeviceId: String,
        serverNowMs: Long,
    ): Result<CircleJoined> = unavailable()

    override suspend fun processSecretBoxes(
        deviceId: String,
        entries: List<CrossDevicePacketEntry>,
        serverNowMs: Long,
        directory: List<SftpRendezvousDevice>,
    ): Result<DriveCircleSecretBatchOutcome> = unavailable()

    private fun <T> unavailable(): Result<T> = Result.failure(UnsupportedOperationException(UNAVAILABLE_MESSAGE))

    private companion object {
        const val UNAVAILABLE_MESSAGE = "Google Drive circle carrier is not available in this build"
    }
}
