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
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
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
) {

    @Inject
    constructor(
        circleStore: DeviceExchangeCircleStore,
        e2eKeyStore: DeviceExchangeE2eKeyStore,
        accountClient: DeviceExchangeAccountClient,
    ) : this(
        circleStore = circleStore,
        e2eKeyStore = e2eKeyStore,
        transport = AccountClientCircleTransport(accountClient),
    )

    suspend fun currentState(deviceId: String): CircleMembershipState = circleStore.state(deviceId)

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
        return executeSteps(entry, steps)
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
        publicEndpoint: String? = entry.publicEndpoint,
        followUpBoxIdProvider: () -> String = { generateBoxId(E2eRandom.secure) },
        random: E2eRandom = E2eRandom.secure,
    ): CircleRotationOutcome {
        requireCircleSupported(entry)
        val self = requireSelf(entry.deviceId)
        val scope = serverScope(entry, publicEndpoint)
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
            when (val result = state.receive(candidate.box.boxId, wireEpoch, candidate.box.box, self)) {
                is SecretBoxResult.Adopted -> {
                    state = result.state
                    check(circleStore.save(entry.deviceId, state)) { "failed to persist adopted circle state" }
                    adoptedCount++
                    republishNeeded = true
                    transport.send(entry, CircleFrames.boxAck(candidate.box.boxId).toAppEnvelope())
                    val record = buildSelfRecord(state, scope, self.deviceId, self.key.publicKey)
                    transport.send(entry, CircleFrames.recordPut(record).toAppEnvelope())
                    if (result.followUpRemovals.isNotEmpty()) {
                        val followSteps = state.followUp(
                            targets = result.followUpRemovals,
                            scope = scope,
                            self = self,
                            boxId = followUpBoxIdProvider(),
                            nowMs = nowMs,
                            random = random,
                        )
                        state = executeSteps(entry, followSteps)
                        followUpRotated = true
                    }
                }
                is SecretBoxResult.KeptCurrent -> {
                    state = result.state
                    keptCurrentCount++
                    transport.send(entry, CircleFrames.boxAck(candidate.box.boxId).toAppEnvelope())
                }
                is SecretBoxResult.Rejected -> {
                    state = result.state
                    circleStore.save(entry.deviceId, state)
                    rejectedCount++
                    Timber.w(
                        "Circle secret box rejected: id=%s reason=%s",
                        hashLogId(candidate.box.boxId),
                        result.reason.name,
                    )
                }
            }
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

    private suspend fun executeSteps(
        entry: DeviceExchangeAccountEntry,
        steps: List<CircleStep>,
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
                    check(circleStore.save(entry.deviceId, step.state)) { "failed to commit circle state" }
                    committed = step.state
                }
            }
        }
        return checkNotNull(committed) { "circle rotation produced no commit step" }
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
