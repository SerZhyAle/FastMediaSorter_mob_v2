package com.sza.fastmediasorter.domain.exchange

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sza.core.exchange.circle.CircleCrypto
import com.sza.core.exchange.circle.CircleFrames
import com.sza.core.exchange.circle.CircleJoinBox
import com.sza.core.exchange.circle.CircleMode
import com.sza.core.exchange.directory.DeviceExchangeCircleRecord
import com.sza.core.exchange.e2e.E2eBytes
import com.sza.core.exchange.e2e.E2eRandom
import com.sza.core.exchange.e2e.E2eRecipient
import com.sza.core.exchange.e2e.E2eSealedBox
import com.sza.core.exchange.e2e.E2eSelf
import com.sza.fastmediasorter.core.notification.CircleJoinNotifier
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.remote.exchange.CircleMembershipManager
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeAccountClient
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeCircleStore
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeE2eKeyStore
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeEnvelope
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeFrameCodec
import com.sza.fastmediasorter.data.remote.exchange.toAppEnvelope
import com.sza.fastmediasorter.data.remote.exchange.toCoreDeviceKey
import com.sza.fastmediasorter.data.repository.DeviceExchangeAccountRepository
import com.sza.fastmediasorter.domain.model.CircleLocalHandoverContract
import com.sza.fastmediasorter.domain.model.CircleLocalHandoverRequest
import com.sza.fastmediasorter.domain.model.CircleLocalHandoverResponse
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import kotlinx.coroutines.flow.first
import timber.log.Timber
import java.io.IOException
import java.security.GeneralSecurityException
import javax.inject.Inject
import javax.inject.Singleton

/** Outcome of sealing a same-phone `circle-join:<linkId>` (`method: "local"`, `proof` omitted) box. */
sealed interface CircleLocalSealResult {
    data class Sealed(val response: CircleLocalHandoverResponse) : CircleLocalSealResult
    data class Refused(val reason: String) : CircleLocalSealResult
}

/** Outcome of opening and persisting a same-phone handover result on the joining app. */
sealed interface CircleLocalJoinResult {
    data class Joined(val entryIdentity: String, val inviterDeviceId: String) : CircleLocalJoinResult
    data class Failed(val reason: String) : CircleLocalJoinResult
}

/** Summary of reversing a same-phone join via `notice-same-pc-undo`. */
data class CircleLocalUndoResult(
    val rotatedToEpoch: Long?,
    val revoked: Boolean,
    val clearedLocalState: Boolean,
)

/** Transport seam so [CircleLocalHandoverUseCase] runs identically over the live client and pure JVM tests. */
interface CircleLocalHandoverTransport {
    suspend fun putCircleRecord(entry: DeviceExchangeAccountEntry, record: DeviceExchangeCircleRecord?)
    suspend fun putCircleBox(entry: DeviceExchangeAccountEntry, envelope: DeviceExchangeEnvelope)
    suspend fun revokeDevice(entry: DeviceExchangeAccountEntry, deviceId: String)
}

/**
 * Coordinates interactive same-phone family app handover (`com.sza.action.CIRCLE_LOCAL_HANDOVER`):
 * - Inviter pins caller `e2eKey` after explicit P8 confirmation, seals `circle-join:<linkId>`
 *   (`method: "local"`, `proof` omitted per DEVICE-EXCHANGE 1.43 items IU/IX), and returns only the
 *   sealed box plus inviter `(deviceId, e2eKey)`.
 * - Joiner opens the box strictly checking `proof == null`, persists `(circleId, circleSecret, epoch)`
 *   in Keystore-backed storage, publishes `circle-record-put`, and posts quiet `notice-same-pc-joined`
 *   with `Undo` (revoke + circle secret rotation).
 */
@Singleton
class CircleLocalHandoverUseCase internal constructor(
    private val circleStore: DeviceExchangeCircleStore,
    private val e2eKeyStore: DeviceExchangeE2eKeyStore,
    private val circleMembership: CircleMembershipManager,
    private val transport: CircleLocalHandoverTransport,
    private val notifier: CircleJoinNotifier?,
    private val accountsProvider: suspend () -> List<DeviceExchangeAccountEntry>,
    private val nowMs: () -> Long,
    private val random: E2eRandom = E2eRandom.secure,
) {

    @Inject
    constructor(
        circleStore: DeviceExchangeCircleStore,
        e2eKeyStore: DeviceExchangeE2eKeyStore,
        circleMembership: CircleMembershipManager,
        accountClient: DeviceExchangeAccountClient,
        accounts: DeviceExchangeAccountRepository,
        notifier: CircleJoinNotifier,
    ) : this(
        circleStore = circleStore,
        e2eKeyStore = e2eKeyStore,
        circleMembership = circleMembership,
        transport = LiveHandoverTransport(accountClient),
        notifier = notifier,
        accountsProvider = { accounts.entries.first() },
        nowMs = System::currentTimeMillis,
    )

    /** Returns an eligible `PERSONAL`-mode inviter entry matching [requestedServerScope] when provided. */
    suspend fun findInviterEntry(requestedServerScope: String?): DeviceExchangeAccountEntry? {
        val normalizedScope = requestedServerScope?.trim()?.takeIf(String::isNotEmpty)
        return accountsProvider()
            .filter { it.mayProduce && it.takesPartInCircle }
            .firstOrNull { entry ->
                val state = circleStore.existing(entry.deviceId)
                state != null &&
                    state.mode == CircleMode.PERSONAL &&
                    state.identity != null &&
                    (normalizedScope == null || scopeString(entry) == normalizedScope)
            }
    }

    /** Returns the first eligible `STRICT`-mode member entry that can join through a linked family app. */
    suspend fun findJoinerCandidateEntry(): DeviceExchangeAccountEntry? {
        val entries = accountsProvider().filter { it.mayProduce && it.takesPartInCircle }
        for (entry in entries) {
            val state = circleStore.state(entry.deviceId)
            if (state.mode == CircleMode.STRICT) return entry
        }
        return null
    }

    /** Builds a secret-free handover request declaring `e2e-v1` and `circle-v1` for [entry]. */
    suspend fun buildRequest(
        entry: DeviceExchangeAccountEntry,
        displayName: String,
    ): CircleLocalHandoverRequest? {
        val key = if (entry.mayProduce && entry.takesPartInCircle) e2eKeyStore.keyFor(entry.deviceId) else null
        return key?.let {
            val cleanName = displayName.trim()
                .take(CircleLocalHandoverContract.MAX_DISPLAY_NAME_LENGTH)
                .ifEmpty { entry.deviceId.take(CircleLocalHandoverContract.MAX_DISPLAY_NAME_LENGTH) }
            CircleLocalHandoverRequest(
                joinerDeviceId = entry.deviceId,
                joinerE2eKey = it.kem,
                joinerDisplayName = cleanName,
                joinerCapabilities = listOf(
                    SftpRendezvousDevice.CAPABILITY_E2E_V1,
                    SftpRendezvousDevice.CAPABILITY_CIRCLE_V1,
                ),
                serverScope = scopeString(entry),
            )
        }
    }

    /**
     * Pins [request]'s caller `e2eKey` and seals a `circle-join:<linkId>` (`method: "local"`, `proof` omitted)
     * HPKE Auth box strictly to that key. Must only be called after explicit P8 user confirmation.
     */
    suspend fun sealForCaller(
        entry: DeviceExchangeAccountEntry,
        request: CircleLocalHandoverRequest,
        callerAppLabel: String,
    ): CircleLocalSealResult {
        val refusal = validateSealPreconditions(entry, request)
        return if (refusal != null) {
            CircleLocalSealResult.Refused(refusal)
        } else {
            performSealForCaller(entry, request, callerAppLabel)
        }
    }

    private suspend fun validateSealPreconditions(
        entry: DeviceExchangeAccountEntry,
        request: CircleLocalHandoverRequest,
    ): String? {
        val expectedScope = scopeString(entry)
        return when {
            !entry.mayProduce || !entry.takesPartInCircle -> "unsupported-entry"
            request.joinerDeviceId == entry.deviceId -> "self-handover"
            request.serverScope != null && request.serverScope != expectedScope -> "scope-mismatch"
            CircleCrypto.decodeKem(request.joinerE2eKey) == null -> "bad-e2e-key"
            else -> null
        }
    }

    private suspend fun performSealForCaller(
        entry: DeviceExchangeAccountEntry,
        request: CircleLocalHandoverRequest,
        callerAppLabel: String,
    ): CircleLocalSealResult {
        val currentState = circleStore.existing(entry.deviceId)
        val identity = currentState?.identity?.takeIf { currentState.mode == CircleMode.PERSONAL }
        val inviterKey = identity?.let { e2eKeyStore.existing(entry.deviceId) }
        return when {
            currentState == null || identity == null -> CircleLocalSealResult.Refused("not-linked")
            inviterKey == null -> CircleLocalSealResult.Refused("missing-inviter-key")
            !circleStore.save(entry.deviceId, currentState.admit(request.joinerDeviceId, request.joinerE2eKey)) ->
                CircleLocalSealResult.Refused("not-stored")
            else -> buildSealedResponse(entry, request, callerAppLabel, identity, inviterKey)
        }
    }

    private fun buildSealedResponse(
        entry: DeviceExchangeAccountEntry,
        request: CircleLocalHandoverRequest,
        callerAppLabel: String,
        identity: com.sza.core.exchange.circle.CircleIdentity,
        inviterKey: com.sza.fastmediasorter.data.security.e2e.E2eDeviceKey,
    ): CircleLocalSealResult {
        val inviterCoreKey = inviterKey.toCoreDeviceKey()
        val self = E2eSelf(entry.deviceId, inviterCoreKey)
        val linkId = E2eBytes.b64url(random.next(CircleCrypto.CIRCLE_ID_LENGTH))
        val joinerKemRaw = requireNotNull(CircleCrypto.decodeKem(request.joinerE2eKey))
        val box = CircleJoinBox.seal(
            identity = identity,
            contextRef = linkId,
            method = CircleJoinBox.METHOD_LOCAL,
            proof = null,
            self = self,
            joiner = E2eRecipient(request.joinerDeviceId, joinerKemRaw),
            nowMs = nowMs(),
            random = random,
        )
        return if (!DeviceExchangeFrameCodec.fitsCircleBoxBound(box)) {
            CircleLocalSealResult.Refused("box-too-large")
        } else {
            Timber.i(
                "Circle local handover sealed for caller=%s link=%s",
                callerAppLabel.take(CircleLocalHandoverContract.MAX_DISPLAY_NAME_LENGTH),
                CircleLocalHandoverContract.hashLogId(linkId),
            )
            CircleLocalSealResult.Sealed(
                CircleLocalHandoverResponse(
                    linkId = linkId,
                    inviterDeviceId = entry.deviceId,
                    inviterE2eKey = inviterCoreKey.kem,
                    joinBoxJson = box.toString(),
                ),
            )
        }
    }

    /**
     * Verifies and opens [response] (`method: "local"`, `proof` strictly absent), stores `(circleId,
     * circleSecret, epoch)` in Keystore-backed storage, publishes `circle-record-put`, and posts the
     * quiet `notice-same-pc-joined` notification with `Undo`.
     */
    suspend fun completeHandover(
        entry: DeviceExchangeAccountEntry,
        response: CircleLocalHandoverResponse,
        inviterProgramLabel: String,
    ): CircleLocalJoinResult {
        val inviterKemRaw = CircleCrypto.decodeKem(response.inviterE2eKey)
        val joinerKey = if (inviterKemRaw != null) e2eKeyStore.existing(entry.deviceId) else null
        val box = if (joinerKey != null) {
            runCatching { JsonParser.parseString(response.joinBoxJson).asJsonObject }.getOrNull()
        } else {
            null
        }
        return when {
            !entry.mayProduce || !entry.takesPartInCircle -> CircleLocalJoinResult.Failed("unsupported-entry")
            response.inviterDeviceId == entry.deviceId -> CircleLocalJoinResult.Failed("self-handover")
            inviterKemRaw == null -> CircleLocalJoinResult.Failed("bad-inviter-key")
            joinerKey == null -> CircleLocalJoinResult.Failed("missing-joiner-key")
            box == null -> CircleLocalJoinResult.Failed("bad-box-json")
            else -> persistOpenedHandover(entry, response, inviterProgramLabel, inviterKemRaw, joinerKey, box)
        }
    }

    private suspend fun persistOpenedHandover(
        entry: DeviceExchangeAccountEntry,
        response: CircleLocalHandoverResponse,
        inviterProgramLabel: String,
        inviterKemRaw: ByteArray,
        joinerKey: com.sza.fastmediasorter.data.security.e2e.E2eDeviceKey,
        box: JsonObject,
    ): CircleLocalJoinResult {
        val self = E2eSelf(entry.deviceId, joinerKey.toCoreDeviceKey())
        // DEVICE-EXCHANGE 1.43 items IU/IX: method "local" MUST omit proof.
        val joined = CircleJoinBox.open(
            box = box,
            contextRef = response.linkId,
            method = CircleJoinBox.METHOD_LOCAL,
            self = self,
            trustsSender = { deviceId, key ->
                deviceId == response.inviterDeviceId && CircleCrypto.equal(key, inviterKemRaw)
            },
            verifyProof = { _, proof -> proof == null },
        )
        val linked = joined?.let {
            circleStore.state(entry.deviceId).link(it.identity, mapOf(it.senderDeviceId to it.senderKem))
        }
        return when {
            joined == null || linked == null -> CircleLocalJoinResult.Failed("verification-failed")
            !circleStore.save(entry.deviceId, linked) -> CircleLocalJoinResult.Failed("not-stored")
            else -> {
                val scopeBytes = circleMembership.serverScope(entry)
                val record = circleMembership.buildSelfRecord(linked, scopeBytes, self.deviceId, self.key.publicKey)
                runBestEffort("circle-record-put deferred") { transport.putCircleRecord(entry, record) }
                notifier?.notifySameDeviceJoined(
                    entryIdentity = entry.identity,
                    deviceId = entry.deviceId,
                    programName = inviterProgramLabel,
                )
                CircleLocalJoinResult.Joined(entry.identity, joined.senderDeviceId)
            }
        }
    }

    private suspend fun runBestEffort(label: String, action: suspend () -> Unit): Boolean = try {
        action()
        true
    } catch (error: IOException) {
        Timber.i(error, "Circle local handover: %s", label)
        false
    } catch (error: GeneralSecurityException) {
        Timber.i(error, "Circle local handover: %s", label)
        false
    } catch (error: IllegalStateException) {
        error.rethrowIfCancellation()
        Timber.i(error, "Circle local handover: %s", label)
        false
    }

    /**
     * Reverses a same-phone join:
     * - When [targetDeviceId] is this device (joiner tapping `Undo`), sends `circle-secret:<E+1>` excluding
     *   self BEFORE `circle-record-put(null)` and `revoke(self)` (because revoking self first closes the
     *   stream needed to publish the rotation), then erases local circle state.
     * - Otherwise delegates to [CircleMembershipManager.removeMember] (revoke before rotation).
     */
    suspend fun undoSameDeviceJoin(
        entry: DeviceExchangeAccountEntry,
        targetDeviceId: String,
        directory: List<SftpRendezvousDevice>,
    ): CircleLocalUndoResult {
        if (targetDeviceId != entry.deviceId) {
            val rotated = circleMembership.removeMember(
                entry = entry,
                targetDeviceId = targetDeviceId,
                directory = directory,
                nowMs = nowMs(),
            )
            return CircleLocalUndoResult(
                rotatedToEpoch = rotated.identity?.epoch,
                revoked = true,
                clearedLocalState = false,
            )
        }
        return undoSelfJoin(entry)
    }

    private suspend fun undoSelfJoin(entry: DeviceExchangeAccountEntry): CircleLocalUndoResult {
        val state = circleStore.existing(entry.deviceId)
        val identity = state?.identity?.takeIf { state.mode == CircleMode.PERSONAL }
        val selfKey = e2eKeyStore.existing(entry.deviceId)
        var rotatedEpoch: Long? = null
        var revoked = false

        if (identity != null && selfKey != null) {
            val self = E2eSelf(entry.deviceId, selfKey.toCoreDeviceKey())
            val recipients = state.trusted
                .filterKeys { it != entry.deviceId && it !in state.removedDeviceIds }
                .entries
                .take(E2eSealedBox.MAX_RECIPIENTS)
                .mapNotNull { (id, kem) -> CircleCrypto.decodeKem(kem)?.let { E2eRecipient(id, it) } }

            if (recipients.isNotEmpty() && identity.epoch < DeviceExchangeCircleRecord.MAX_EPOCH) {
                val nextEpoch = identity.epoch + 1
                val newSecret = random.next(CircleCrypto.SECRET_LENGTH)
                val payload = JsonObject().apply {
                    addProperty("v", 1)
                    addProperty("circleId", identity.circleId)
                    addProperty("epoch", nextEpoch)
                    addProperty("prevEpoch", identity.epoch)
                    addProperty("circleSecret", E2eBytes.b64url(newSecret))
                    add("removedDeviceIds", JsonArray().apply { add(entry.deviceId) })
                    addProperty("issuedAt", CircleCrypto.rfc3339(nowMs()))
                }
                val rotationBox = E2eSealedBox.seal(
                    payload = payload,
                    context = E2eSealedBox.circleSecretContext(nextEpoch),
                    sender = self,
                    recipients = recipients,
                    random = random,
                )
                val boxPut = CircleFrames.secretBoxPut(
                    CircleMembershipManager.generateBoxId(random),
                    nextEpoch,
                    recipients.map { it.deviceId },
                    rotationBox,
                ).toAppEnvelope()
                if (DeviceExchangeFrameCodec.fitsCircleBoxBound(rotationBox)) {
                    val sent = runBestEffort("failed to publish secret rotation") {
                        transport.putCircleBox(entry, boxPut)
                    }
                    if (sent) rotatedEpoch = nextEpoch
                }
            }
            runBestEffort("circle-record clear failed") { transport.putCircleRecord(entry, null) }
            revoked = runBestEffort("self revoke failed") { transport.revokeDevice(entry, entry.deviceId) }
        }
        circleStore.forget(entry.deviceId)
        return CircleLocalUndoResult(
            rotatedToEpoch = rotatedEpoch,
            revoked = revoked,
            clearedLocalState = true,
        )
    }

    internal fun scopeString(entry: DeviceExchangeAccountEntry): String =
        String(circleMembership.serverScope(entry), Charsets.UTF_8)

    private class LiveHandoverTransport(
        private val accountClient: DeviceExchangeAccountClient,
    ) : CircleLocalHandoverTransport {
        override suspend fun putCircleRecord(entry: DeviceExchangeAccountEntry, record: DeviceExchangeCircleRecord?) {
            accountClient.putCircleRecord(entry, record)
        }

        override suspend fun putCircleBox(entry: DeviceExchangeAccountEntry, envelope: DeviceExchangeEnvelope) {
            accountClient.putCircleBox(entry, envelope)
        }

        override suspend fun revokeDevice(entry: DeviceExchangeAccountEntry, deviceId: String) {
            accountClient.revokeDevice(entry, deviceId)
        }
    }
}
