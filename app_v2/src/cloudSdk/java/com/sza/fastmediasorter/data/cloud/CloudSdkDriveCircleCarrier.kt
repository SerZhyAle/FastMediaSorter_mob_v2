package com.sza.fastmediasorter.data.cloud

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sza.core.exchange.circle.CircleCrypto
import com.sza.core.exchange.circle.CircleJoined
import com.sza.core.exchange.circle.CircleLink
import com.sza.core.exchange.circle.CircleLinkJoiner
import com.sza.core.exchange.circle.CircleMembershipState
import com.sza.core.exchange.circle.CircleMode
import com.sza.core.exchange.circle.SecretBoxResult
import com.sza.core.exchange.directory.DeviceExchangeCircleRecord
import com.sza.core.exchange.directory.DeviceExchangeDeviceRecord
import com.sza.core.exchange.e2e.E2eSelf
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.remote.exchange.CircleDirectoryHealing
import com.sza.fastmediasorter.data.remote.exchange.CircleMembershipManager
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeCircleStore
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeE2eKeyStore
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeFrameCodec
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.model.transfer.CrossDevicePacketEntry
import com.sza.fastmediasorter.domain.model.transfer.CrossDevicePacketExpiry
import com.sza.fastmediasorter.domain.model.transfer.CrossDevicePacketManifest
import com.sza.fastmediasorter.domain.model.transfer.CrossDevicePayloadKind
import com.sza.fastmediasorter.domain.model.transfer.DriveCirclePackets
import com.sza.fastmediasorter.domain.model.transfer.DriveCommandParty
import com.sza.fastmediasorter.domain.transfer.CrossDeviceTransferRepository
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton
import com.sza.core.exchange.e2e.E2eDeviceKey as CoreE2eDeviceKey
import com.sza.fastmediasorter.data.security.e2e.E2eDeviceKey as LegacyE2eDeviceKey

/**
 * `SRC_CLOUD_SDK` implementation of [DriveCircleCarrier] over the app's private `appDataFolder`
 * queue (`drive.appdata` scope only; never touches `driveAccessShared` or clear `access` records).
 */
@Singleton
class CloudSdkDriveCircleCarrier @Inject constructor(
    private val repository: CrossDeviceTransferRepository,
    private val circleStore: DeviceExchangeCircleStore,
    private val e2eKeyStore: DeviceExchangeE2eKeyStore,
) : DriveCircleCarrier {

    override val isAvailable: Boolean = true

    override suspend fun buildSelfCircleRecord(deviceId: String): DeviceExchangeCircleRecord? {
        val state = circleStore.state(deviceId)
        val identity = state.identity?.takeIf { state.mode == CircleMode.PERSONAL }
        val key = if (identity != null) e2eKeyStore.existing(deviceId) else null
        return if (identity != null && key != null) {
            CircleCrypto.record(
                identity = identity,
                scope = CircleCrypto.driveScope(),
                deviceId = deviceId,
                kem = key.publicKey,
            )
        } else {
            null
        }
    }

    override fun verifyDeviceRecord(state: CircleMembershipState, device: SftpRendezvousDevice): Boolean {
        val identity = state.identity?.takeIf { state.mode == CircleMode.PERSONAL }
        val pinned = state.trusted[device.deviceId]
        val allowed = identity != null &&
            device.deviceId !in state.removedDeviceIds &&
            (pinned == null || pinned == device.e2eKem)
        return allowed && CircleCrypto.isMember(
            identity = requireNotNull(identity),
            scope = CircleCrypto.driveScope(),
            deviceId = device.deviceId,
            kem = device.e2eKem,
            capabilities = device.capabilities,
            record = device.circle,
        )
    }

    @Suppress("LongParameterList")
    override suspend fun publishJoinRequest(
        packetId: String,
        sender: DriveCommandParty,
        target: DriveCommandParty,
        linkId: String,
        proof: String,
        nowMs: Long,
    ): Result<CrossDevicePacketManifest> = buildAndPublish {
        DriveCirclePackets.joinRequest(packetId, nowMs, sender, target, linkId, proof)
    }

    @Suppress("LongParameterList")
    override suspend fun publishJoinBox(
        packetId: String,
        sender: DriveCommandParty,
        target: DriveCommandParty,
        contextRef: String,
        boxJson: String,
        nowMs: Long,
    ): Result<CrossDevicePacketManifest> = buildAndPublish {
        val parsed = parseBoundedBox(boxJson)
            ?: throw IllegalArgumentException("CIRCLE_JOIN_BOX box is invalid or exceeds size limit")
        DriveCirclePackets.joinBox(packetId, nowMs, sender, target, contextRef, parsed.toString())
    }

    @Suppress("LongParameterList")
    override suspend fun publishSecretBox(
        packetId: String,
        sender: DriveCommandParty,
        target: DriveCommandParty,
        contextRef: String,
        epoch: Long,
        boxJson: String,
        nowMs: Long,
    ): Result<CrossDevicePacketManifest> = buildAndPublish {
        val parsed = parseBoundedBox(boxJson)
            ?: throw IllegalArgumentException("CIRCLE_SECRET_BOX box is invalid or exceeds size limit")
        DriveCirclePackets.secretBox(packetId, nowMs, sender, target, contextRef, epoch, parsed.toString())
    }

    override suspend fun listCirclePackets(): Result<DriveCirclePacketBatch> =
        repository.listQueue().map { snapshot ->
            val fresh = snapshot.entries.filterNot {
                CrossDevicePacketExpiry.isExpired(it, snapshot.serverNowMs)
            }
            DriveCirclePacketBatch(
                joinRequests = fresh.filter {
                    it.manifest.payloadKind == CrossDevicePayloadKind.CIRCLE_JOIN_REQUEST
                },
                joinBoxes = fresh.filter {
                    it.manifest.payloadKind == CrossDevicePayloadKind.CIRCLE_JOIN_BOX
                },
                secretBoxes = fresh.filter {
                    it.manifest.payloadKind == CrossDevicePayloadKind.CIRCLE_SECRET_BOX
                },
                serverNowMs = snapshot.serverNowMs,
            )
        }

    override suspend fun openJoinBox(
        link: CircleLink,
        entry: CrossDevicePacketEntry,
        selfDeviceId: String,
        serverNowMs: Long,
    ): Result<CircleJoined> = runCatching {
        val manifest = entry.manifest
        require(manifest.payloadKind == CrossDevicePayloadKind.CIRCLE_JOIN_BOX) {
            "Expected CIRCLE_JOIN_BOX packet"
        }
        require(!CrossDevicePacketExpiry.isExpired(entry, serverNowMs)) {
            "CIRCLE_JOIN_BOX expired on Drive clock"
        }
        require(manifest.contextRef == link.linkId) { "CIRCLE_JOIN_BOX contextRef mismatch" }
        val box = parseBoundedBox(manifest.box)
            ?: throw IllegalArgumentException("CIRCLE_JOIN_BOX box is missing, invalid, or oversized")
        val self = requireSelf(selfDeviceId)
        CircleLinkJoiner.open(link, box, CircleCrypto.driveScope(), self)
            ?: error(
                "Drive circle join box rejected: id=${CircleMembershipManager.hashLogId(entry.packetId)}",
            )
    }.onFailure { it.rethrowIfCancellation() }

    /**
     * Applies Rule 2 strict-`localEpoch` tag-verified healing (`DEVICE-EXCHANGE` 1.63 item `KD`) and pins
     * newly verified Drive circle members into [circleStore].
     */
    suspend fun refreshDirectoryMembers(
        deviceId: String,
        directory: List<SftpRendezvousDevice>,
        pinnedTrustKeys: Map<String, String> = emptyMap(),
    ): Boolean {
        val current = circleStore.state(deviceId)
        val pending = circleStore.pendingEvictionDeviceIds(deviceId)
        val scope = CircleCrypto.driveScope()
        val healed = CircleDirectoryHealing.healRemovedPeers(
            state = current,
            directory = directory,
            scopeBytes = scope,
            selfDeviceId = deviceId,
            pendingEvictionDeviceIds = pending,
            pinnedTrustKeys = pinnedTrustKeys,
        )
        val refreshed = healed.state.refresh(
            directory.map(CircleMembershipManager::toCoreDeviceRecord),
            scope,
            deviceId,
        )
        val changed = refreshed.trusted != current.trusted || refreshed.removedDeviceIds != current.removedDeviceIds
        return changed && circleStore.save(deviceId, refreshed)
    }

    override suspend fun processSecretBoxes(
        deviceId: String,
        entries: List<CrossDevicePacketEntry>,
        serverNowMs: Long,
        directory: List<SftpRendezvousDevice>,
    ): Result<DriveCircleSecretBatchOutcome> = runCatching {
        val self = requireSelf(deviceId)
        val coreDirectory = directory.map(CircleMembershipManager::toCoreDeviceRecord)
        val scope = CircleCrypto.driveScope()
        var state = circleStore.state(deviceId)
        val counters = SecretBoxCounters()
        val candidates = sortSecretEntries(
            entries.filter { entry ->
                entry.manifest.payloadKind == CrossDevicePayloadKind.CIRCLE_SECRET_BOX &&
                    !CrossDevicePacketExpiry.isExpired(entry, serverNowMs) &&
                    entry.packetId !in state.rejectedBoxIds
            },
        )
        for (candidate in candidates) {
            state = applyOneSecretBox(deviceId, self, candidate, state, coreDirectory, scope, counters)
        }
        DriveCircleSecretBatchOutcome(
            state = state,
            adoptedCount = counters.adoptedCount,
            keptCurrentCount = counters.keptCurrentCount,
            rejectedCount = counters.rejectedCount,
            deletedPacketIds = counters.deletedIds,
        )
    }.onFailure { it.rethrowIfCancellation() }

    private class SecretBoxCounters(
        var adoptedCount: Int = 0,
        var keptCurrentCount: Int = 0,
        var rejectedCount: Int = 0,
        val deletedIds: MutableList<String> = mutableListOf(),
    )

    private suspend fun applyOneSecretBox(
        deviceId: String,
        self: E2eSelf,
        candidate: ScoredEntry,
        currentState: CircleMembershipState,
        coreDirectory: List<DeviceExchangeDeviceRecord>,
        scope: ByteArray,
        counters: SecretBoxCounters,
    ): CircleMembershipState {
        val epoch = candidate.epoch
        val box = candidate.box
        if (epoch == null || box == null || candidate.boxHash == null) {
            counters.rejectedCount++
            Timber.w(
                "Drive circle secret box rejected (malformed): id=%s",
                CircleMembershipManager.hashLogId(candidate.entry.packetId),
            )
            return currentState
        }
        val result = currentState.receive(
            candidate.entry.packetId,
            epoch,
            box,
            coreDirectory,
            scope,
            self,
        )
        return when (result) {
            is SecretBoxResult.Adopted -> {
                check(circleStore.save(deviceId, result.state)) { "failed to persist adopted Drive circle state" }
                if (result.followUpRemovals.isNotEmpty()) {
                    val pending = circleStore.pendingEvictionDeviceIds(deviceId) + result.followUpRemovals
                    circleStore.savePendingEvictionDeviceIds(deviceId, pending)
                }
                counters.adoptedCount++
                deleteQuietly(candidate.entry, counters)
                result.state
            }
            is SecretBoxResult.KeptCurrent -> {
                persistIfTrustedChanged(deviceId, currentState, result.state)
                counters.keptCurrentCount++
                deleteQuietly(candidate.entry, counters)
                result.state
            }
            is SecretBoxResult.Rejected -> {
                counters.rejectedCount++
                Timber.w(
                    "Drive circle secret box rejected: id=%s reason=%s",
                    CircleMembershipManager.hashLogId(candidate.entry.packetId),
                    result.reason.name,
                )
                // Keep SENDER_NOT_MEMBER out of rejectedBoxIds so the box retries after member refresh.
                if (result.reason != SecretBoxResult.Reason.SENDER_NOT_MEMBER) {
                    circleStore.save(deviceId, result.state)
                    result.state
                } else {
                    persistIfTrustedChanged(deviceId, currentState, result.state)
                    currentState
                }
            }
            // Undecidable yet: keep the packet pending and preserve any newly refreshed trusted pins.
            is SecretBoxResult.RetryAfterRefresh -> {
                persistIfTrustedChanged(deviceId, currentState, result.state)
                counters.rejectedCount++
                Timber.w(
                    "Drive circle secret box left pending: id=%s reason=%s",
                    CircleMembershipManager.hashLogId(candidate.entry.packetId),
                    result.reason.name,
                )
                result.state
            }
        }
    }

    private suspend fun persistIfTrustedChanged(
        deviceId: String,
        previous: CircleMembershipState,
        updated: CircleMembershipState,
    ) {
        if (updated.trusted != previous.trusted) {
            circleStore.save(deviceId, updated)
        }
    }

    private suspend fun deleteQuietly(entry: CrossDevicePacketEntry, counters: SecretBoxCounters) {
        if (repository.deletePacket(entry).isSuccess) {
            counters.deletedIds += entry.packetId
        }
    }

    private suspend fun buildAndPublish(
        build: () -> CrossDevicePacketManifest,
    ): Result<CrossDevicePacketManifest> {
        val manifest = runCatching(build)
            .onFailure { it.rethrowIfCancellation() }
            .getOrElse { return Result.failure(it) }
        return repository.publishPacket(manifest, emptyList())
    }

    private fun parseBoundedBox(boxJson: String?): JsonObject? {
        if (boxJson.isNullOrBlank()) return null
        return runCatching { JsonParser.parseString(boxJson) }
            .getOrNull()
            ?.takeIf { it.isJsonObject }
            ?.asJsonObject
            ?.takeIf(DeviceExchangeFrameCodec::fitsCircleBoxBound)
    }

    private suspend fun requireSelf(deviceId: String): E2eSelf {
        val legacyKey = e2eKeyStore.existing(deviceId)
            ?: error("E2E key unavailable for Drive circle operation")
        return E2eSelf(deviceId, toCoreKey(legacyKey))
    }

    private fun toCoreKey(legacyKey: LegacyE2eDeviceKey): CoreE2eDeviceKey {
        val scalar = legacyKey.exportPrivateForSecretStore()
        return try {
            CoreE2eDeviceKey.fromPrivate(scalar)
        } finally {
            scalar.fill(0)
        }
    }

    private data class ScoredEntry(
        val entry: CrossDevicePacketEntry,
        val epoch: Long?,
        val box: JsonObject?,
        val boxHash: ByteArray?,
    )

    private fun sortSecretEntries(entries: List<CrossDevicePacketEntry>): List<ScoredEntry> = entries
        .map { entry ->
            val box = parseBoundedBox(entry.manifest.box)
            val hash = box?.let { runCatching { CircleCrypto.boxHash(it) }.getOrNull() }
            ScoredEntry(entry, entry.manifest.epoch, box, hash)
        }
        .sortedWith { left, right ->
            val epochCompare = (left.epoch ?: Long.MAX_VALUE).compareTo(right.epoch ?: Long.MAX_VALUE)
            if (epochCompare != 0) {
                epochCompare
            } else {
                val leftHash = left.boxHash
                val rightHash = right.boxHash
                when {
                    leftHash != null && rightHash != null -> CircleCrypto.compareUnsigned(leftHash, rightHash)
                    leftHash != null -> -1
                    rightHash != null -> 1
                    else -> left.entry.packetId.compareTo(right.entry.packetId)
                }
            }
        }
}
