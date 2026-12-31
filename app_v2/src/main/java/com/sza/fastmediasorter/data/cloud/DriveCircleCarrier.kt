package com.sza.fastmediasorter.data.cloud

import com.sza.core.exchange.circle.CircleJoined
import com.sza.core.exchange.circle.CircleLink
import com.sza.core.exchange.circle.CircleMembershipState
import com.sza.core.exchange.directory.DeviceExchangeCircleRecord
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.model.transfer.CrossDevicePacketEntry
import com.sza.fastmediasorter.domain.model.transfer.CrossDevicePacketManifest
import com.sza.fastmediasorter.domain.model.transfer.DriveCommandParty

/** Active `circle-v1` packets read from Drive `cross_device_transfer`, filtered by Drive's clock. */
data class DriveCirclePacketBatch(
    val joinRequests: List<CrossDevicePacketEntry>,
    val joinBoxes: List<CrossDevicePacketEntry>,
    val secretBoxes: List<CrossDevicePacketEntry>,
    val serverNowMs: Long,
)

/** Result of opening and applying queued Drive `CIRCLE_SECRET_BOX` rotation packets. */
data class DriveCircleSecretBatchOutcome(
    val state: CircleMembershipState,
    val adoptedCount: Int,
    val keptCurrentCount: Int,
    val rejectedCount: Int,
    val deletedPacketIds: List<String>,
)

/**
 * Flavor-isolated contract for the Google Drive `appDataFolder` `circle-v1` carrier
 * (`DEVICE-EXCHANGE` 1.43 item IX / P23, `PERSONAL-ACCESS-CIRCLE-2026-12-26.md` §8.1).
 *
 * Flavors declaring `SRC_CLOUD_SDK` bind the real implementation; `foss` binds an inert No-Op so
 * zero Google SDK dependencies or flavor guards leak into `src/main/`.
 * All tags are bound strictly to `scopeBytes = "drive"`, and item X clear-`access` opt-in stays
 * completely outside this carrier.
 */
interface DriveCircleCarrier {

    val isAvailable: Boolean

    /** Builds this device's Drive-scoped `circle` record (`scopeBytes = "drive"`), or null when unavailable/STRICT. */
    suspend fun buildSelfCircleRecord(deviceId: String): DeviceExchangeCircleRecord?

    /** Verifies a peer's Drive device record strictly under `scopeBytes = "drive"`; rejects server-scoped tags. */
    fun verifyDeviceRecord(state: CircleMembershipState, device: SftpRendezvousDevice): Boolean

    @Suppress("LongParameterList")
    suspend fun publishJoinRequest(
        packetId: String,
        sender: DriveCommandParty,
        target: DriveCommandParty,
        linkId: String,
        proof: String,
        nowMs: Long,
    ): Result<CrossDevicePacketManifest>

    @Suppress("LongParameterList")
    suspend fun publishJoinBox(
        packetId: String,
        sender: DriveCommandParty,
        target: DriveCommandParty,
        contextRef: String,
        boxJson: String,
        nowMs: Long,
    ): Result<CrossDevicePacketManifest>

    @Suppress("LongParameterList")
    suspend fun publishSecretBox(
        packetId: String,
        sender: DriveCommandParty,
        target: DriveCommandParty,
        contextRef: String,
        epoch: Long,
        boxJson: String,
        nowMs: Long,
    ): Result<CrossDevicePacketManifest>

    /** Lists unexpired `CIRCLE_JOIN_REQUEST`, `CIRCLE_JOIN_BOX`, and `CIRCLE_SECRET_BOX` packets on Drive's clock. */
    suspend fun listCirclePackets(): Result<DriveCirclePacketBatch>

    /** Opens a `CIRCLE_JOIN_BOX` HPKE Auth box verified against [link] and `scopeBytes = "drive"`. */
    suspend fun openJoinBox(
        link: CircleLink,
        entry: CrossDevicePacketEntry,
        selfDeviceId: String,
        serverNowMs: Long,
    ): Result<CircleJoined>

    /** Processes queued `CIRCLE_SECRET_BOX` packets sorted ascending by `(epoch, boxHash)`. */
    suspend fun processSecretBoxes(
        deviceId: String,
        entries: List<CrossDevicePacketEntry>,
        serverNowMs: Long,
        directory: List<SftpRendezvousDevice> = emptyList(),
    ): Result<DriveCircleSecretBatchOutcome>
}
