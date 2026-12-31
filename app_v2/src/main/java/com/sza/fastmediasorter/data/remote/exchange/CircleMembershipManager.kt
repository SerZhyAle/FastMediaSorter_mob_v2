package com.sza.fastmediasorter.data.remote.exchange

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.sza.core.exchange.circle.CircleCrypto
import com.sza.core.exchange.circle.CircleDevice
import com.sza.core.exchange.circle.CircleFrames
import com.sza.core.exchange.circle.CircleMembershipState
import com.sza.core.exchange.circle.CircleMode
import com.sza.core.exchange.circle.CircleStep
import com.sza.core.exchange.circle.SecretBoxResult
import com.sza.core.exchange.directory.DeviceExchangeCircleRecord
import com.sza.core.exchange.directory.DeviceExchangeDeviceRecord
import com.sza.core.exchange.directory.DeviceExchangePlayPair
import com.sza.core.exchange.directory.DeviceExchangeReceiverDeclaration
import com.sza.core.exchange.e2e.E2eBytes
import com.sza.core.exchange.e2e.E2eRandom
import com.sza.core.exchange.e2e.E2eSelf
import com.sza.fastmediasorter.data.remote.sftp.anywhere.SftpRendezvousCodec
import com.sza.fastmediasorter.data.repository.settings.ExchangeE2eTrustStore
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import com.sza.core.exchange.DeviceExchangeEnvelope as CoreEnvelope

/** One record from `circle-box-queue` (DEVICE-EXCHANGE 1.43 section 67.2). */
data class CircleQueuedBox(
    val boxId: String,
    val kind: String,
    val contextRef: String,
    val epoch: Long?,
    val storedAt: String?,
    val sourceDeviceId: String?,
    val box: JsonObject,
) {
    // Never print the sealed box or raw boxId to logs (section 67.3 log redaction).
    override fun toString(): String =
        "CircleQueuedBox(boxIdHash=${CircleMembershipManager.hashLogId(boxId)}, kind=$kind, epoch=$epoch)"
}

/** Result of reconciling a directory snapshot with pinned circle keys and known-members memory. */
data class CircleDirectorySyncResult(
    val pinnedNew: Boolean,
    val newlyJoined: List<SftpRendezvousDevice>,
)

/** Summary of processing queued `circle-secret` rotation boxes (section 67.6.3). */
data class CircleRotationOutcome(
    val state: CircleMembershipState,
    val adoptedCount: Int,
    val keptCurrentCount: Int,
    val rejectedCount: Int,
    val followUpRotated: Boolean,
    val republishNeeded: Boolean,
)

/** Transport seam so [CircleMembershipManager] can send ordered frames over the live client or a test spy. */
interface CircleWireTransport {
    suspend fun send(entry: DeviceExchangeAccountEntry, envelope: DeviceExchangeEnvelope)
}

/**
 * Coordinates `circle-v1` membership verification, one-act member removal (`revoke` before `circle-box-put`),
 * deterministic `boxHash` concurrent tie-breaking, and `E + 1 -> E + 2` union convergence on top of
 * `com.sza.core.exchange.circle.*` (DEVICE-EXCHANGE 1.43-1.47 section 67).
 */
@Singleton
class CircleMembershipManager internal constructor(
    private val circleStore: DeviceExchangeCircleStore,
    private val e2eKeyStore: DeviceExchangeE2eKeyStore,
    private val transport: CircleWireTransport,
    private val e2eTrustStore: ExchangeE2eTrustStore? = null,
) {

    @Inject
    constructor(
        circleStore: DeviceExchangeCircleStore,
        e2eKeyStore: DeviceExchangeE2eKeyStore,
        accountClient: DeviceExchangeAccountClient,
        e2eTrustStore: ExchangeE2eTrustStore,
    ) : this(
        circleStore = circleStore,
        e2eKeyStore = e2eKeyStore,
        transport = AccountClientCircleTransport(accountClient),
        e2eTrustStore = e2eTrustStore,
    )

    private val stateMutex = Mutex()

    suspend fun currentState(deviceId: String): CircleMembershipState = circleStore.state(deviceId)

    /**
     * Pins every directory member that passes section 3.4 into [circleStore].
     * Returns true when at least one newly verified member was added to `trusted`.
     */
    suspend fun refreshDirectoryMembers(
        entry: DeviceExchangeAccountEntry,
        directory: List<SftpRendezvousDevice>,
        publicEndpoint: String? = entry.publicEndpoint,
    ): Boolean = syncDirectoryMembers(entry, directory, publicEndpoint).pinnedNew

    /**
     * Reconciles [directory] with pinned circle keys and local known-members memory (`WINDOW.md` 0.42 section 4a).
     * When known-members memory is absent, unseeded, or belongs to a different circle, existing verified and
     * same-circle peers (including behind peers that do not verify yet) are recorded silently with no notice.
     */
    suspend fun syncDirectoryMembers(
        entry: DeviceExchangeAccountEntry,
        directory: List<SftpRendezvousDevice>,
        publicEndpoint: String? = entry.publicEndpoint,
    ): CircleDirectorySyncResult {
        if (!entry.takesPartInCircle || directory.isEmpty()) {
            return CircleDirectorySyncResult(pinnedNew = false, newlyJoined = emptyList())
        }
        val scope = serverScope(entry, publicEndpoint)
        val coreDirectory = directory.map(::toCoreDeviceRecord)
        return stateMutex.withLock {
            val current = circleStore.state(entry.deviceId)
            val identity = current.identity?.takeIf { current.mode == CircleMode.PERSONAL }
                ?: return@withLock CircleDirectorySyncResult(pinnedNew = false, newlyJoined = emptyList())
            val pendingEvictions = circleStore.pendingEvictionDeviceIds(entry.deviceId)
            val pinnedTrust = e2eTrustStore?.trusted(entry.deviceId).orEmpty()
            val healed = CircleDirectoryHealing.healRemovedPeers(
                state = current,
                directory = directory,
                scopeBytes = scope,
                selfDeviceId = entry.deviceId,
                pendingEvictionDeviceIds = pendingEvictions,
                pinnedTrustKeys = pinnedTrust,
            )
            val refreshed = healed.state.refresh(coreDirectory, scope, entry.deviceId)
            val changed = refreshed.trusted != current.trusted ||
                refreshed.removedDeviceIds != current.removedDeviceIds
            val pinnedNew = if (!changed) {
                false
            } else {
                circleStore.save(entry.deviceId, refreshed)
            }
            healed.healedPeers.forEach { (peerId, kem) ->
                e2eTrustStore?.pin(entry.deviceId, peerId, kem)
            }
            val verifiedIds = refreshed.devices(coreDirectory, scope, entry.deviceId)
                .mapTo(HashSet()) { it.deviceId }
            val newlyJoined = reconcileKnownMembersLocked(
                deviceId = entry.deviceId,
                identity = identity,
                refreshed = refreshed,
                directory = directory,
                verifiedIds = verifiedIds,
                healedIds = healed.healedPeers.keys,
            )
            CircleDirectorySyncResult(pinnedNew = pinnedNew, newlyJoined = newlyJoined)
        }
    }

    @Suppress("LongParameterList")
    private suspend fun reconcileKnownMembersLocked(
        deviceId: String,
        identity: com.sza.core.exchange.circle.CircleIdentity,
        refreshed: CircleMembershipState,
        directory: List<SftpRendezvousDevice>,
        verifiedIds: Set<String>,
        healedIds: Set<String> = emptySet(),
    ): List<SftpRendezvousDevice> {
        val existingKnown = circleStore.knownMembers(deviceId)
        val activePeers = directory.filter { device ->
            device.deviceId != deviceId && device.deviceId !in refreshed.removedDeviceIds
        }
        if (existingKnown == null || !existingKnown.seeded || existingKnown.circleId != identity.circleId) {
            val seedIds = activePeers.asSequence()
                .filter { it.deviceId in verifiedIds || it.circle?.id == identity.circleId }
                .mapTo(LinkedHashSet()) { it.deviceId }
            circleStore.saveKnownMembers(
                deviceId,
                CircleKnownMembers(identity.circleId, seeded = true, memberDeviceIds = seedIds),
            )
            return emptyList()
        }
        val updatedIds = existingKnown.memberDeviceIds
            .filterNotTo(LinkedHashSet()) { it in refreshed.removedDeviceIds }
        // Healed peers were previously admitted and lifted by Rule 2 tag proof, so record them silently.
        updatedIds += healedIds
        val newlyJoined = activePeers.filter { it.deviceId in verifiedIds && it.deviceId !in updatedIds }
        activePeers.forEach { device ->
            val rec = device.circle
            if (rec != null && rec.id == identity.circleId && rec.epoch < identity.epoch) {
                updatedIds += device.deviceId
            }
        }
        newlyJoined.forEach { updatedIds += it.deviceId }
        if (updatedIds != existingKnown.memberDeviceIds) {
            circleStore.saveKnownMembers(deviceId, existingKnown.copy(memberDeviceIds = updatedIds))
        }
        return newlyJoined
    }

    /**
     * Records a directly admitted peer in local known-members memory when already seeded for [circleId].
     * Returns true when this peer should be announced as newly joined (false if already known).
     */
    suspend fun recordAdmittedMember(deviceId: String, circleId: String, peerDeviceId: String): Boolean =
        stateMutex.withLock {
            val existing = circleStore.knownMembers(deviceId)
            if (existing != null && existing.seeded && existing.circleId == circleId) {
                if (peerDeviceId in existing.memberDeviceIds) {
                    false
                } else {
                    circleStore.saveKnownMembers(
                        deviceId,
                        existing.copy(memberDeviceIds = existing.memberDeviceIds + peerDeviceId),
                    )
                    true
                }
            } else {
                // Keep memory unseeded so the first directory snapshot records pre-existing peers silently.
                true
            }
        }

    private suspend fun forgetKnownMembers(deviceId: String, removedIds: Set<String>) {
        if (removedIds.isEmpty()) return
        stateMutex.withLock {
            val existing = circleStore.knownMembers(deviceId) ?: return
            val remaining = existing.memberDeviceIds - removedIds
            if (remaining.size != existing.memberDeviceIds.size) {
                circleStore.saveKnownMembers(deviceId, existing.copy(memberDeviceIds = remaining))
            }
        }
    }

    /** Clears [peerDeviceId] from local-only `pendingEvictionDeviceIds` after explicit OOB admission (1.63 KD). */
    suspend fun clearPendingEviction(deviceId: String, peerDeviceId: String) {
        stateMutex.withLock {
            val current = circleStore.pendingEvictionDeviceIds(deviceId)
            if (peerDeviceId in current) {
                circleStore.savePendingEvictionDeviceIds(deviceId, current - peerDeviceId)
            }
        }
    }

    /** Pins [kem] for [peerDeviceId] in the E2E trust store when valid (1.63 KD healing / OOB lift). */
    suspend fun pinTrustedPeer(deviceId: String, peerDeviceId: String, kem: String) {
        if (CircleCrypto.decodeKem(kem) != null) {
            e2eTrustStore?.pin(deviceId, peerDeviceId, kem)
        }
    }

    /**
     * Builds the canonical server `scopeBytes` (`server/<canonicalEndpoint>/<lowercaseLogin>`) of section 67.2.
     * Falls back to the entry's normalized `host:port` when `publicEndpoint` is absent.
     */
    fun serverScope(
        entry: DeviceExchangeAccountEntry,
        publicEndpoint: String? = entry.publicEndpoint,
    ): ByteArray {
        val endpoint = publicEndpoint?.trim()?.takeIf(String::isNotEmpty)
            ?: formatEndpoint(entry.host, entry.port)
        return CircleCrypto.serverScope(endpoint, entry.login)
    }

    /**
     * Verifies directory peers against [state] using canonical [scopeBytes] (section 67.3.4).
     * Rejects unverified, wrong-epoch, missing-tag, or server-injected records and flags `keyChanged` peers.
     */
    fun verifyDirectoryMembers(
        state: CircleMembershipState,
        directory: List<SftpRendezvousDevice>,
        scopeBytes: ByteArray,
        selfDeviceId: String,
    ): List<CircleDevice> = state.devices(directory.map(::toCoreDeviceRecord), scopeBytes, selfDeviceId)

    /** Returns true iff [device] carries a valid `circle.tag` for [state] and [scopeBytes] and is not evicted. */
    fun isVerifiedMember(
        state: CircleMembershipState,
        device: SftpRendezvousDevice,
        scopeBytes: ByteArray,
    ): Boolean {
        val identity = state.identity?.takeIf { state.mode == CircleMode.PERSONAL }
        val pinned = state.trusted[device.deviceId]
        val eligible = identity != null &&
            device.deviceId !in state.removedDeviceIds &&
            (pinned == null || pinned == device.e2eKem)
        return eligible && CircleCrypto.isMember(
            identity = requireNotNull(identity),
            scope = scopeBytes,
            deviceId = device.deviceId,
            kem = device.e2eKem,
            capabilities = device.capabilities,
            record = device.circle,
        )
    }

    /** Computes this device's signed `circle` record for `circle-record-put`, or null in `STRICT` mode. */
    fun buildSelfRecord(
        state: CircleMembershipState,
        scopeBytes: ByteArray,
        selfDeviceId: String,
        selfKemRaw: ByteArray,
    ): DeviceExchangeCircleRecord? {
        val identity = state.identity?.takeIf { state.mode == CircleMode.PERSONAL } ?: return null
        return CircleCrypto.record(identity, scopeBytes, selfDeviceId, selfKemRaw)
    }

    /**
     * One-act member removal (section 67.6.1, P14): sends `revoke` BEFORE `circle-box-put` for `E + 1`,
     * validates the 96 KiB box bound, persists the rotated state to [circleStore], and publishes the new
     * `circle` tag via `circle-record-put`.
     */
    suspend fun removeMember(
        entry: DeviceExchangeAccountEntry,
        targetDeviceId: String,
        directory: List<SftpRendezvousDevice>,
        nowMs: Long,
        publicEndpoint: String? = entry.publicEndpoint,
        boxId: String? = null,
        random: E2eRandom = E2eRandom.secure,
    ): CircleMembershipState {
        // DEVICE-EXCHANGE 1.57 item JX: a revoked entry rotates no secret; check before takesPartInCircle.
        if (entry.revoked) {
            val revokeOnly = DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_REVOKE) {
                addProperty(KEY_DEVICE_ID, targetDeviceId)
            }
            transport.send(entry, revokeOnly)
            forgetKnownMembers(entry.deviceId, setOf(targetDeviceId))
            return circleStore.state(entry.deviceId)
        }
        requireCircleSupported(entry)
        val self = requireSelf(entry.deviceId)
        val state = circleStore.state(entry.deviceId)
        val scope = serverScope(entry, publicEndpoint)
        val resolvedBoxId = boxId ?: generateBoxId(random)
        val steps = state.remove(
            targetDeviceId = targetDeviceId,
            directory = directory.map(::toCoreDeviceRecord),
            scope = scope,
            self = self,
            boxId = resolvedBoxId,
            nowMs = nowMs,
            random = random,
        )
        val committed = executeSteps(entry, steps, fallbackState = state)
        if (committed.identity?.epoch != state.identity?.epoch) {
            clearPendingEvictionsCovered(entry.deviceId, committed.removedDeviceIds)
        }
        forgetKnownMembers(entry.deviceId, setOf(targetDeviceId))
        return committed
    }

    private suspend fun clearPendingEvictionsCovered(deviceId: String, coveredIds: Set<String>) {
        val pending = circleStore.pendingEvictionDeviceIds(deviceId)
        val remaining = pending - coveredIds
        if (remaining.size != pending.size) {
            circleStore.savePendingEvictionDeviceIds(deviceId, remaining)
        }
    }

    /**
     * Processes queued `kind == "secret"` boxes sorted strictly ascending by `(epoch, boxHash)` (section 67.6.3).
     * Applies the deterministic `boxHash` tie-breaker on concurrent rotations and immediately executes a
     * follow-up rotation `E + 1 -> E + 2` when this device lost a concurrent removal tie-break, keeping the
     * union of removed device IDs excluded.
     */
    suspend fun processSecretBoxes(
        entry: DeviceExchangeAccountEntry,
        boxes: List<CircleQueuedBox>,
        nowMs: Long,
        directory: List<SftpRendezvousDevice> = emptyList(),
        publicEndpoint: String? = entry.publicEndpoint,
        followUpBoxIdProvider: () -> String = { generateBoxId(E2eRandom.secure) },
        random: E2eRandom = E2eRandom.secure,
    ): CircleRotationOutcome {
        requireCircleSupported(entry)
        val self = requireSelf(entry.deviceId)
        val scope = serverScope(entry, publicEndpoint)
        val coreDirectory = directory.map(::toCoreDeviceRecord)
        var state = circleStore.state(entry.deviceId)
        var adoptedCount = 0
        var keptCurrentCount = 0
        var rejectedCount = 0
        var followUpRotated = false
        var republishNeeded = false

        val secretBoxes = boxes.filter { it.kind == KIND_SECRET && it.boxId !in state.rejectedBoxIds }
        val sorted = sortSecretBoxes(secretBoxes)

        for (candidate in sorted) {
            val wireEpoch = candidate.epoch
            if (wireEpoch == null || candidate.boxHash == null) {
                rejectedCount++
                Timber.w("Circle secret box rejected (malformed): id=%s", hashLogId(candidate.box.boxId))
                continue
            }
            val (result, updatedState) = receiveAndPersistSecretBox(
                deviceId = entry.deviceId,
                boxId = candidate.box.boxId,
                wireEpoch = wireEpoch,
                box = candidate.box.box,
                coreDirectory = coreDirectory,
                scope = scope,
                self = self,
            )
            state = updatedState
            when (result) {
                is SecretBoxResult.Adopted -> {
                    adoptedCount++
                    republishNeeded = true
                    val followUp = handleAdoptedSecretBox(
                        entry, candidate.box.boxId, result, state, coreDirectory, scope, self,
                        followUpBoxIdProvider, nowMs, random,
                    )
                    state = followUp.first
                    if (followUp.second) followUpRotated = true
                }
                is SecretBoxResult.KeptCurrent -> {
                    keptCurrentCount++
                    transport.send(entry, CircleFrames.boxAck(candidate.box.boxId).toAppEnvelope())
                }
                is SecretBoxResult.Rejected -> {
                    rejectedCount++
                    logSkippedBox("rejected", candidate.box.boxId, result.reason)
                }
                is SecretBoxResult.RetryAfterRefresh -> {
                    rejectedCount++
                    logSkippedBox("left pending", candidate.box.boxId, result.reason)
                }
            }
        }
        if (adoptedCount > 0 && state.removedDeviceIds.isNotEmpty()) {
            forgetKnownMembers(entry.deviceId, state.removedDeviceIds)
        }
        return CircleRotationOutcome(
            state = state,
            adoptedCount = adoptedCount,
            keptCurrentCount = keptCurrentCount,
            rejectedCount = rejectedCount,
            followUpRotated = followUpRotated,
            republishNeeded = republishNeeded,
        )
    }

    @Suppress("LongParameterList")
    private suspend fun handleAdoptedSecretBox(
        entry: DeviceExchangeAccountEntry,
        boxId: String,
        result: SecretBoxResult.Adopted,
        currentState: CircleMembershipState,
        coreDirectory: List<DeviceExchangeDeviceRecord>,
        scope: ByteArray,
        self: E2eSelf,
        followUpBoxIdProvider: () -> String,
        nowMs: Long,
        random: E2eRandom,
    ): Pair<CircleMembershipState, Boolean> {
        transport.send(entry, CircleFrames.boxAck(boxId).toAppEnvelope())
        val record = buildSelfRecord(currentState, scope, self.deviceId, self.key.publicKey)
        transport.send(entry, CircleFrames.recordPut(record).toAppEnvelope())
        if (result.followUpRemovals.isNotEmpty()) {
            // Persist before attempting E'+1 so crashes or behind-deferrals keep healing closed (1.63 KD).
            val pending = circleStore.pendingEvictionDeviceIds(entry.deviceId) + result.followUpRemovals
            circleStore.savePendingEvictionDeviceIds(entry.deviceId, pending)
        }
        val mayFollowUp = result.followUpRemovals.isNotEmpty() &&
            currentState.mayGiveSecret(coreDirectory, self.deviceId, entry.revoked)
        return if (mayFollowUp) {
            val followUpBoxId = followUpBoxIdProvider()
            val updated = executeSteps(
                entry = entry,
                steps = currentState.followUp(result.followUpRemovals, scope, self, followUpBoxId, nowMs, random),
                fallbackState = currentState,
            )
            clearPendingEvictionsCovered(entry.deviceId, result.followUpRemovals)
            updated to true
        } else {
            currentState to false
        }
    }

    private fun logSkippedBox(outcome: String, boxId: String, reason: SecretBoxResult.Reason) {
        Timber.w("Circle secret box %s: id=%s reason=%s", outcome, hashLogId(boxId), reason.name)
    }

    private suspend fun receiveAndPersistSecretBox(
        deviceId: String,
        boxId: String,
        wireEpoch: Long,
        box: JsonObject,
        coreDirectory: List<DeviceExchangeDeviceRecord>,
        scope: ByteArray,
        self: E2eSelf,
    ): Pair<SecretBoxResult, CircleMembershipState> = stateMutex.withLock {
        val latest = circleStore.state(deviceId)
        when (val result = latest.receive(boxId, wireEpoch, box, coreDirectory, scope, self)) {
            is SecretBoxResult.Adopted -> {
                check(circleStore.save(deviceId, result.state)) { "failed to persist adopted circle state" }
                result to result.state
            }
            is SecretBoxResult.KeptCurrent -> {
                persistIfTrustedChanged(deviceId, latest, result.state)
                result to result.state
            }
            is SecretBoxResult.Rejected -> {
                // Keep SENDER_NOT_MEMBER out of rejectedBoxIds so the box retries after a directory refresh.
                if (result.reason != SecretBoxResult.Reason.SENDER_NOT_MEMBER) {
                    circleStore.save(deviceId, result.state)
                    result to result.state
                } else {
                    persistIfTrustedChanged(deviceId, latest, result.state)
                    result to latest
                }
            }
            // Undecidable yet: leave box pending (not acked, not rejected), preserving any refreshed pins.
            is SecretBoxResult.RetryAfterRefresh -> {
                persistIfTrustedChanged(deviceId, latest, result.state)
                result to result.state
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

    private suspend fun executeSteps(
        entry: DeviceExchangeAccountEntry,
        steps: List<CircleStep>,
        fallbackState: CircleMembershipState,
    ): CircleMembershipState {
        var committed: CircleMembershipState? = null
        for (step in steps) {
            when (step) {
                is CircleStep.Send -> {
                    val envelope = step.frame.toAppEnvelope()
                    if (envelope.type == DeviceExchangeEnvelope.TYPE_CIRCLE_BOX_PUT) {
                        val box = requireNotNull(envelope.obj(DeviceExchangeEnvelope.KEY_BOX)) {
                            "circle-box-put missing box object"
                        }
                        if (!DeviceExchangeFrameCodec.fitsCircleBoxBound(box)) {
                            throw DeviceExchangeRefusedException(DeviceExchangeEnvelope.REASON_LIMIT_REACHED)
                        }
                    }
                    transport.send(entry, envelope)
                }
                is CircleStep.Commit -> {
                    stateMutex.withLock {
                        check(circleStore.save(entry.deviceId, step.state)) { "failed to commit circle state" }
                    }
                    committed = step.state
                }
            }
        }
        // Behind removal emits only a revoke Send step with no Commit (DEVICE-EXCHANGE 1.57 item JX).
        return committed ?: fallbackState
    }

    private suspend fun requireSelf(deviceId: String): E2eSelf {
        val legacyKey = e2eKeyStore.existing(deviceId)
            ?: throw DeviceExchangeRefusedException(DeviceExchangeEnvelope.REASON_UNAVAILABLE)
        return E2eSelf(deviceId, legacyKey.toCoreDeviceKey())
    }

    private fun requireCircleSupported(entry: DeviceExchangeAccountEntry) {
        if (!entry.takesPartInCircle) {
            throw DeviceExchangeRefusedException(DeviceExchangeEnvelope.REASON_UNSUPPORTED)
        }
    }

    private data class ScoredSecretBox(
        val box: CircleQueuedBox,
        val epoch: Long?,
        val boxHash: ByteArray?,
    )

    private fun sortSecretBoxes(boxes: List<CircleQueuedBox>): List<ScoredSecretBox> = boxes
        .map { item ->
            val hash = runCatching { CircleCrypto.boxHash(item.box) }.getOrNull()
            ScoredSecretBox(item, item.epoch, hash)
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
                    else -> left.box.boxId.compareTo(right.box.boxId)
                }
            }
        }

    private class AccountClientCircleTransport(
        private val accountClient: DeviceExchangeAccountClient,
    ) : CircleWireTransport {
        override suspend fun send(entry: DeviceExchangeAccountEntry, envelope: DeviceExchangeEnvelope) {
            when (envelope.type) {
                DeviceExchangeEnvelope.TYPE_REVOKE -> {
                    val target = requireNotNull(envelope.string(KEY_DEVICE_ID)) { "revoke missing deviceId" }
                    accountClient.revokeDevice(entry, target)
                }
                DeviceExchangeEnvelope.TYPE_CIRCLE_BOX_PUT -> accountClient.putCircleBox(entry, envelope)
                DeviceExchangeEnvelope.TYPE_CIRCLE_BOX_ACK -> {
                    val boxId = requireNotNull(envelope.string(DeviceExchangeEnvelope.KEY_BOX_ID)) {
                        "circle-box-ack missing boxId"
                    }
                    accountClient.ackCircleBox(entry, boxId)
                }
                DeviceExchangeEnvelope.TYPE_CIRCLE_RECORD_PUT -> {
                    val circleObj = envelope.obj(DeviceExchangeEnvelope.KEY_CIRCLE)
                    val record = circleObj?.let(SftpRendezvousCodec::decodeCircle)
                    accountClient.putCircleRecord(entry, record)
                }
                else -> accountClient.sendCircleRelay(entry, envelope)
            }
        }
    }

    companion object {
        const val KIND_JOIN = "join"
        const val KIND_SECRET = "secret"
        private const val BOX_ID_BYTES = 16
        private const val LOG_HASH_BYTES = 4
        private const val KEY_DEVICE_ID = "deviceId"

        fun generateBoxId(random: E2eRandom = E2eRandom.secure): String =
            E2eBytes.b64url(random.next(BOX_ID_BYTES))

        /** First 8 lower-case hex characters of SHA-256(UTF8(id)) per section 67.3 log redaction. */
        fun hashLogId(id: String): String =
            E2eBytes.hex(E2eBytes.sha256(E2eBytes.utf8(id)).copyOf(LOG_HASH_BYTES))

        /** Parses `circle-box-queue` `records` array into [CircleQueuedBox] items, skipping malformed items. */
        fun parseQueuedBoxes(queueEnvelope: DeviceExchangeEnvelope): List<CircleQueuedBox> {
            val array = queueEnvelope.members.get(DeviceExchangeEnvelope.KEY_RECORDS) as? JsonArray
                ?: return emptyList()
            return array.mapNotNull { element ->
                val obj = element.takeIf(JsonElement::isJsonObject)?.asJsonObject ?: return@mapNotNull null
                val boxId = obj.stringOrNull(DeviceExchangeEnvelope.KEY_BOX_ID)?.takeIf(String::isNotEmpty)
                    ?: return@mapNotNull null
                val kind = obj.stringOrNull(DeviceExchangeEnvelope.KEY_KIND)?.takeIf(String::isNotEmpty)
                    ?: return@mapNotNull null
                val contextRef = obj.stringOrNull(DeviceExchangeEnvelope.KEY_CONTEXT_REF)?.takeIf(String::isNotEmpty)
                    ?: return@mapNotNull null
                val box = obj.get(DeviceExchangeEnvelope.KEY_BOX)?.takeIf(JsonElement::isJsonObject)?.asJsonObject
                    ?: return@mapNotNull null
                CircleQueuedBox(
                    boxId = boxId,
                    kind = kind,
                    contextRef = contextRef,
                    epoch = obj.longOrNull(DeviceExchangeEnvelope.KEY_EPOCH),
                    storedAt = obj.stringOrNull(DeviceExchangeEnvelope.KEY_STORED_AT),
                    sourceDeviceId = obj.stringOrNull(DeviceExchangeEnvelope.KEY_SOURCE_DEVICE_ID),
                    box = box,
                )
            }
        }

        internal fun toCoreDeviceRecord(device: SftpRendezvousDevice): DeviceExchangeDeviceRecord =
            DeviceExchangeDeviceRecord(
                deviceId = device.deviceId,
                deviceName = device.deviceName,
                product = device.product,
                productVersion = device.productVersion,
                platform = device.platform,
                roles = device.roles,
                presence = device.presence,
                updatedAtMs = device.updatedAtMs,
                writtenAtMs = device.writtenAtMs,
                ttlSeconds = device.ttlSeconds,
                receiver = device.receiver?.let { r ->
                    DeviceExchangeReceiverDeclaration(
                        modes = r.modes,
                        transports = r.transports,
                        plays = r.plays?.map { DeviceExchangePlayPair(it.mode, it.transport) },
                    )
                },
                offlineReason = device.offlineReason,
                capabilities = device.capabilities,
                e2eKem = device.e2eKem,
                lastSeenMs = device.lastSeenMs,
                circle = device.circle,
            )

        private fun formatEndpoint(host: String, port: Int): String {
            val lower = host.trim().lowercase(Locale.ROOT)
            return if (':' in lower && !lower.startsWith("[")) "[$lower]:$port" else "$lower:$port"
        }

        private fun JsonObject.stringOrNull(key: String): String? =
            get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

        private fun JsonObject.longOrNull(key: String): Long? =
            get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asString?.toLongOrNull()
    }
}

/** Converts a `com.sza.core.exchange.DeviceExchangeEnvelope` into an `app_v2` [DeviceExchangeEnvelope]. */
fun CoreEnvelope.toAppEnvelope(): DeviceExchangeEnvelope =
    DeviceExchangeEnvelope(type = type, members = members.deepCopy())
