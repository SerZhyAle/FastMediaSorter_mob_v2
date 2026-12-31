package com.sza.fastmediasorter.domain.exchange

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sza.core.exchange.circle.CircleCrypto
import com.sza.core.exchange.circle.CircleFrames
import com.sza.core.exchange.circle.CircleHandover
import com.sza.core.exchange.circle.CircleJoinBox
import com.sza.core.exchange.circle.CircleJoined
import com.sza.core.exchange.circle.CircleMembershipState
import com.sza.core.exchange.circle.CircleMode
import com.sza.core.exchange.directory.DeviceExchangeCircleRecord
import com.sza.core.exchange.e2e.E2eBytes
import com.sza.core.exchange.e2e.E2eRandom
import com.sza.core.exchange.e2e.E2eRecipient
import com.sza.core.exchange.e2e.E2eSealedBox
import com.sza.core.exchange.e2e.E2eSelf
import com.sza.fastmediasorter.core.notification.CircleJoinNotifier
import com.sza.fastmediasorter.core.security.PrivateDiagnosticValues
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.remote.exchange.CircleMembershipManager
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeAccountClient
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeCircleStore
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeDirectory
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeE2eKeyStore
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeEnvelope
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeFrameCodec
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeRefusedException
import com.sza.fastmediasorter.data.remote.exchange.toAppEnvelope
import com.sza.fastmediasorter.data.remote.exchange.toCoreDeviceKey
import com.sza.fastmediasorter.data.repository.DeviceExchangeAccountRepository
import com.sza.fastmediasorter.domain.model.CircleLocalHandoverContract
import com.sza.fastmediasorter.domain.model.CircleLocalHandoverRequest
import com.sza.fastmediasorter.domain.model.CircleLocalHandoverResponse
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.DeviceExchangeEnrollResult
import com.sza.fastmediasorter.domain.model.DeviceExchangePairingCode
import com.sza.fastmediasorter.domain.model.ExchangeConnectionStringCodec
import com.sza.fastmediasorter.domain.model.ExchangeEndpoint
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.model.SftpShareId
import com.sza.fastmediasorter.domain.usecase.exchange.ManageExchangeAccountsUseCase
import com.sza.fastmediasorter.domain.usecase.exchange.ObserveExchangeServerStatusUseCase
import kotlinx.coroutines.flow.first
import timber.log.Timber
import java.io.IOException
import java.security.GeneralSecurityException
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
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
    suspend fun requestPairingCode(entry: DeviceExchangeAccountEntry): DeviceExchangePairingCode
    suspend fun listDirectory(entry: DeviceExchangeAccountEntry): DeviceExchangeDirectory?
    fun currentLiveDirectory(identity: String): DeviceExchangeDirectory? = null
    suspend fun enrollWithPreGeneratedKey(
        endpoint: ExchangeEndpoint,
        login: String,
        pairingCode: String,
        certificateFingerprint: String?,
        fixedDeviceId: String,
    ): DeviceExchangeEnrollResult
    suspend fun removeAccountEntry(entry: DeviceExchangeAccountEntry)
    suspend fun retireOwnIdentity(entry: DeviceExchangeAccountEntry) = Unit
}

/**
 * Coordinates interactive same-phone family app handover (`com.sza.action.CIRCLE_LOCAL_HANDOVER`):
 * - Inviter checks non-behind `PERSONAL` entry (item JX), pins caller `e2eKey` after explicit P8 confirmation,
 *   optionally requests a single-use pairing code on v2 (DEVICE-EXCHANGE 1.60 section 81 item KB), seals
 *   `circle-join:<linkId>` (`method: "local"`, `proof` omitted), and returns the handover result.
 * - Joiner opens the box strictly checking `proof == null`, enrolls with the exact pre-generated key on v2,
 *   checks item JY against a fresh directory snapshot, persists `(circleId, circleSecret, epoch)` in Keystore-
 *   backed storage, publishes `circle-record-put`, and posts quiet `notice-same-pc-joined` with `Undo`.
 */
@Singleton
@Suppress("LongParameterList")
class CircleLocalHandoverUseCase internal constructor(
    private val circleStore: DeviceExchangeCircleStore,
    private val e2eKeyStore: DeviceExchangeE2eKeyStore,
    private val circleMembership: CircleMembershipManager,
    private val transport: CircleLocalHandoverTransport,
    private val notifier: CircleJoinNotifier?,
    private val accountsProvider: suspend () -> List<DeviceExchangeAccountEntry>,
    private val nowMs: () -> Long,
    private val random: E2eRandom = E2eRandom.secure,
    private val deviceIdGenerator: () -> String = SftpShareId::generate,
) {

    @Inject
    @Suppress("LongParameterList")
    constructor(
        circleStore: DeviceExchangeCircleStore,
        e2eKeyStore: DeviceExchangeE2eKeyStore,
        circleMembership: CircleMembershipManager,
        accountClient: DeviceExchangeAccountClient,
        accounts: DeviceExchangeAccountRepository,
        notifier: CircleJoinNotifier,
        manageAccounts: dagger.Lazy<ManageExchangeAccountsUseCase>,
        observeServerStatus: dagger.Lazy<ObserveExchangeServerStatusUseCase>,
    ) : this(
        circleStore = circleStore,
        e2eKeyStore = e2eKeyStore,
        circleMembership = circleMembership,
        transport = LiveHandoverTransport(accountClient, accounts, manageAccounts, observeServerStatus),
        notifier = notifier,
        accountsProvider = { accounts.entries.first() },
        nowMs = System::currentTimeMillis,
    )

    private val enrollCooldownUntilMs = AtomicLong(0L)

    /** Returns true while account-less handover is paused after a failure or cancel (item JK 10-min cooldown). */
    fun isEnrollHandoverOnCooldown(): Boolean = nowMs() < enrollCooldownUntilMs.get()

    /** Starts the 10-minute cooldown after a failed or canceled account-less enrolment handover. */
    fun recordEnrollHandoverFailure() {
        enrollCooldownUntilMs.set(nowMs() + ENROLL_FAILURE_COOLDOWN_MS)
    }

    /**
     * Returns an eligible non-behind `PERSONAL`-mode inviter entry matching [requestedServerScope] when provided
     * (DEVICE-EXCHANGE 1.57 item JX), preferring online entries and then the outgoing entry.
     */
    suspend fun findInviterEntry(requestedServerScope: String?): DeviceExchangeAccountEntry? {
        val normalizedScope = requestedServerScope?.trim()?.takeIf(String::isNotEmpty)
        val candidates = accountsProvider()
            .filter { it.mayProduce && it.takesPartInCircle }
            .mapNotNull { entry ->
                val state = circleStore.existing(entry.deviceId)
                val eligible = state != null &&
                    state.mode == CircleMode.PERSONAL &&
                    state.identity != null &&
                    (normalizedScope == null || scopeString(entry) == normalizedScope)
                if (eligible) entry to requireNotNull(state) else null
            }
            .sortedWith(
                compareByDescending<Pair<DeviceExchangeAccountEntry, CircleMembershipState>> { (entry, _) ->
                    transport.currentLiveDirectory(entry.identity) != null
                }
                    .thenByDescending { (entry, _) -> entry.outgoing }
                    .thenByDescending { (entry, _) -> entry.lastAnsweredAtMs ?: 0L },
            )
        for ((entry, state) in candidates) {
            val directory = resolveDirectory(entry)?.devices.orEmpty()
            val allowed = state.mayGiveSecret(
                directory = directory.map(CircleMembershipManager::toCoreDeviceRecord),
                selfId = entry.deviceId,
                tokenRevoked = entry.revoked,
            )
            if (allowed) return entry
        }
        return null
    }

    /** Returns the first `STRICT` or behind `PERSONAL` member entry that can join through a linked family app. */
    suspend fun findJoinerCandidateEntry(): DeviceExchangeAccountEntry? =
        accountsProvider()
            .filter { it.mayProduce && it.takesPartInCircle }
            .firstOrNull { isJoinerCandidate(it) }

    private suspend fun isJoinerCandidate(entry: DeviceExchangeAccountEntry): Boolean {
        val state = circleStore.state(entry.deviceId)
        return when (state.mode) {
            CircleMode.STRICT -> true
            CircleMode.PERSONAL -> state.isBehind(
                directory = resolveDirectory(entry)?.devices.orEmpty().map(CircleMembershipManager::toCoreDeviceRecord),
                selfId = entry.deviceId,
                tokenRevoked = entry.revoked,
            )
        }
    }

    /** Builds a secret-free v1 handover request declaring `e2e-v1` and `circle-v1` for [entry]. */
    suspend fun buildRequest(
        entry: DeviceExchangeAccountEntry,
        displayName: String,
    ): CircleLocalHandoverRequest? {
        val key = if (entry.mayProduce && entry.takesPartInCircle) e2eKeyStore.keyFor(entry.deviceId) else null
        return key?.let {
            CircleLocalHandoverRequest(
                formatVersion = CircleLocalHandoverContract.FORMAT_VERSION_V1,
                needsEnroll = false,
                joinerDeviceId = entry.deviceId,
                joinerE2eKey = it.kem,
                joinerDisplayName = normalizeDisplayName(displayName, entry.deviceId),
                joinerCapabilities = HANDOVER_CAPABILITIES,
                serverScope = scopeString(entry),
            )
        }
    }

    /**
     * Builds a secret-free v2 handover request for an app without an exchange account (DEVICE-EXCHANGE 1.60 KB).
     * Pre-generates and stores a fresh `(deviceId, e2eKey)` in Keystore without persisting any account entry.
     * Returns null when the item JK failure cooldown is active or the key cannot be created.
     */
    suspend fun buildAccountlessRequest(displayName: String): CircleLocalHandoverRequest? {
        val deviceId = if (isEnrollHandoverOnCooldown()) null else deviceIdGenerator()
        val key = deviceId?.let { e2eKeyStore.keyFor(it) }
        return if (deviceId != null && key != null) {
            CircleLocalHandoverRequest(
                formatVersion = CircleLocalHandoverContract.FORMAT_VERSION_V2,
                needsEnroll = true,
                joinerDeviceId = deviceId,
                joinerE2eKey = key.kem,
                joinerDisplayName = normalizeDisplayName(displayName, deviceId),
                joinerCapabilities = HANDOVER_CAPABILITIES,
                serverScope = null,
            )
        } else {
            null
        }
    }

    /** Cleans up an unused pre-generated key and records the item JK cooldown after cancel or failure. */
    suspend fun cancelAccountlessHandover(preGeneratedDeviceId: String) {
        e2eKeyStore.forget(preGeneratedDeviceId)
        recordEnrollHandoverFailure()
    }

    /** Removes an unused pre-generated key without adjusting cooldown. */
    suspend fun cleanupPreGeneratedKey(preGeneratedDeviceId: String) {
        e2eKeyStore.forget(preGeneratedDeviceId)
    }

    /**
     * Pins [request]'s caller `e2eKey` and seals a `circle-join:<linkId>` (`method: "local"`, `proof` omitted)
     * HPKE Auth box strictly to that key. On v2, calls `pairing-request` only after verifying item JX.
     * Must only be called after explicit P8 user confirmation.
     */
    suspend fun sealForCaller(
        entry: DeviceExchangeAccountEntry,
        request: CircleLocalHandoverRequest,
        callerAppLabel: String,
    ): CircleLocalSealResult {
        val refusal = validateLocalSealPreconditions(scopeString(entry), entry, request)
        return if (refusal != null) {
            CircleLocalSealResult.Refused(refusal)
        } else {
            performSealForCaller(entry, request, callerAppLabel)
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
        val directory = if (currentState != null && identity != null && inviterKey != null) {
            resolveDirectory(entry)?.devices.orEmpty()
        } else {
            emptyList()
        }
        val mayGive = currentState != null &&
            currentState.mayGiveSecret(
                directory = directory.map(CircleMembershipManager::toCoreDeviceRecord),
                selfId = entry.deviceId,
                tokenRevoked = entry.revoked,
            )
        return when {
            currentState == null || identity == null -> CircleLocalSealResult.Refused("not-linked")
            // DEVICE-EXCHANGE 1.63 item KD (C23/R56): silent repair MUST refuse a removed sibling.
            request.repair && request.joinerDeviceId in currentState.removedDeviceIds ->
                CircleLocalSealResult.Refused(REASON_REMOVED)
            inviterKey == null -> CircleLocalSealResult.Refused("missing-inviter-key")
            !mayGive -> CircleLocalSealResult.Refused("behind")
            else -> sealAfterPrechecks(entry, request, callerAppLabel, currentState, identity, inviterKey)
        }
    }

    @Suppress("LongParameterList")
    private suspend fun sealAfterPrechecks(
        entry: DeviceExchangeAccountEntry,
        request: CircleLocalHandoverRequest,
        callerAppLabel: String,
        currentState: CircleMembershipState,
        identity: com.sza.core.exchange.circle.CircleIdentity,
        inviterKey: com.sza.fastmediasorter.data.security.e2e.E2eDeviceKey,
    ): CircleLocalSealResult {
        val prepared = if (request.formatVersion == CircleLocalHandoverContract.FORMAT_VERSION_V2) {
            prepareV2EnrollFields(entry)
        } else {
            V2EnrollPreparation.Ready(null)
        }
        val admitted = if (prepared is V2EnrollPreparation.Ready) {
            val nextState = currentState.admit(request.joinerDeviceId, request.joinerE2eKey)
            circleStore.save(entry.deviceId, nextState)
        } else {
            false
        }
        if (admitted) {
            circleMembership.clearPendingEviction(entry.deviceId, request.joinerDeviceId)
            circleMembership.pinTrustedPeer(entry.deviceId, request.joinerDeviceId, request.joinerE2eKey)
            circleMembership.recordAdmittedMember(entry.deviceId, identity.circleId, request.joinerDeviceId)
        }
        return when {
            prepared is V2EnrollPreparation.Refused -> CircleLocalSealResult.Refused(prepared.reason)
            !admitted -> CircleLocalSealResult.Refused("not-stored")
            else -> buildSealedHandoverResponse(
                entry = entry,
                request = request,
                callerAppLabel = callerAppLabel,
                identity = identity,
                inviterKey = inviterKey,
                enrollFields = (prepared as V2EnrollPreparation.Ready).fields,
                nowMs = nowMs(),
                random = random,
            )
        }
    }

    private suspend fun prepareV2EnrollFields(entry: DeviceExchangeAccountEntry): V2EnrollPreparation =
        prepareV2Enroll(entry, transport)

    /**
     * Verifies and opens a v1 [response] (`method: "local"`, `proof` strictly absent), checks item JY against
     * a fresh directory snapshot when available, stores `(circleId, circleSecret, epoch)` in Keystore-backed
     * storage, publishes `circle-record-put`, and posts the quiet `notice-same-pc-joined` notification with `Undo`.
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
        return if (joined == null) {
            CircleLocalJoinResult.Failed("verification-failed")
        } else {
            saveJoinedHandover(entry, self, joined, inviterProgramLabel)
        }
    }

    /**
     * Opens all candidate handover responses (`method: "local"`, `proof` strictly absent), reads a single
     * directory snapshot, selects the highest non-behind epoch via [CircleHandover.selectBest] regardless of
     * answer order (DEVICE-EXCHANGE 1.57 item JY), persists it, publishes `circle-record-put`, and notifies.
     */
    suspend fun completeBestHandover(
        entry: DeviceExchangeAccountEntry,
        responses: List<Pair<CircleLocalHandoverResponse, String>>,
    ): CircleLocalJoinResult {
        val joinerKey = if (entry.mayProduce && entry.takesPartInCircle) {
            e2eKeyStore.existing(entry.deviceId)
        } else {
            null
        }
        return when {
            !entry.mayProduce || !entry.takesPartInCircle -> CircleLocalJoinResult.Failed("unsupported-entry")
            joinerKey == null -> CircleLocalJoinResult.Failed("missing-joiner-key")
            else -> selectAndPersistBestHandover(entry, E2eSelf(entry.deviceId, joinerKey.toCoreDeviceKey()), responses)
        }
    }

    private suspend fun selectAndPersistBestHandover(
        entry: DeviceExchangeAccountEntry,
        self: E2eSelf,
        responses: List<Pair<CircleLocalHandoverResponse, String>>,
    ): CircleLocalJoinResult {
        val opened = responses.mapNotNull { (response, label) ->
            openLocalResponse(entry.deviceId, self, response)?.let { joined -> joined to label }
        }
        val currentState = circleStore.state(entry.deviceId)
        val directory = if (opened.isNotEmpty()) transport.listDirectory(entry) else null
        val coreDirectory = directory?.devices.orEmpty().map(CircleMembershipManager::toCoreDeviceRecord)
        val best = if (opened.isNotEmpty()) {
            CircleHandover.selectBest(
                candidates = opened.map { it.first },
                selfId = entry.deviceId,
                directory = coreDirectory,
                currentIdentity = currentState.identity?.takeIf { currentState.mode == CircleMode.PERSONAL },
                removedDeviceIds = currentState.removedDeviceIds,
            )
        } else {
            null
        }
        return when {
            opened.isEmpty() -> CircleLocalJoinResult.Failed("verification-failed")
            best == null -> CircleLocalJoinResult.Failed("box-behind")
            else -> persistSelectedHandover(
                entry,
                self,
                currentState,
                best,
                directory,
                opened.first { it.first === best }.second,
            )
        }
    }

    private fun openLocalResponse(
        selfDeviceId: String,
        self: E2eSelf,
        response: CircleLocalHandoverResponse,
    ): CircleJoined? {
        val inviterKemRaw = if (response.inviterDeviceId != selfDeviceId) {
            CircleCrypto.decodeKem(response.inviterE2eKey)
        } else {
            null
        }
        val box = inviterKemRaw?.let {
            runCatching { JsonParser.parseString(response.joinBoxJson).asJsonObject }.getOrNull()
        }
        return if (inviterKemRaw != null && box != null) {
            // DEVICE-EXCHANGE 1.43 items IU/IX: method "local" MUST omit proof.
            CircleJoinBox.open(
                box = box,
                contextRef = response.linkId,
                method = CircleJoinBox.METHOD_LOCAL,
                self = self,
                trustsSender = { deviceId, key ->
                    deviceId == response.inviterDeviceId && CircleCrypto.equal(key, inviterKemRaw)
                },
                verifyProof = { _, proof -> proof == null },
            )
        } else {
            null
        }
    }

    private suspend fun saveJoinedHandover(
        entry: DeviceExchangeAccountEntry,
        self: E2eSelf,
        joined: CircleJoined,
        inviterProgramLabel: String,
    ): CircleLocalJoinResult {
        val currentState = circleStore.state(entry.deviceId)
        val directory = transport.listDirectory(entry)
        val coreDirectory = directory?.devices.orEmpty().map(CircleMembershipManager::toCoreDeviceRecord)
        val selected = CircleHandover.selectBest(
            candidates = listOf(joined),
            selfId = entry.deviceId,
            directory = coreDirectory,
            currentIdentity = currentState.identity?.takeIf { currentState.mode == CircleMode.PERSONAL },
            removedDeviceIds = currentState.removedDeviceIds,
        ) ?: return CircleLocalJoinResult.Failed("box-behind")
        return persistSelectedHandover(entry, self, currentState, selected, directory, inviterProgramLabel)
    }

    @Suppress("LongParameterList")
    private suspend fun persistSelectedHandover(
        entry: DeviceExchangeAccountEntry,
        self: E2eSelf,
        currentState: CircleMembershipState,
        joined: CircleJoined,
        directory: DeviceExchangeDirectory?,
        inviterProgramLabel: String,
    ): CircleLocalJoinResult {
        val linked = currentState.link(joined.identity, mapOf(joined.senderDeviceId to joined.senderKem))
        return when {
            !circleStore.save(entry.deviceId, linked) -> CircleLocalJoinResult.Failed("not-stored")
            else -> {
                circleStore.clearKnownMembers(entry.deviceId)
                if (directory != null) {
                    runBestEffortHandover("known-members seed skipped") {
                        circleMembership.refreshDirectoryMembers(entry, directory.devices)
                    }
                }
                publishAndNotifyJoined(entry, self, linked, joined.senderDeviceId, inviterProgramLabel)
            }
        }
    }

    private suspend fun publishAndNotifyJoined(
        entry: DeviceExchangeAccountEntry,
        self: E2eSelf,
        linked: CircleMembershipState,
        inviterDeviceId: String,
        inviterProgramLabel: String,
    ): CircleLocalJoinResult {
        val scopeBytes = circleMembership.serverScope(entry)
        val record = circleMembership.buildSelfRecord(linked, scopeBytes, self.deviceId, self.key.publicKey)
        runBestEffortHandover("circle-record-put deferred") { transport.putCircleRecord(entry, record) }
        notifier?.notifySameDeviceJoined(
            entryIdentity = entry.identity,
            deviceId = entry.deviceId,
            programName = inviterProgramLabel,
        )
        return CircleLocalJoinResult.Joined(entry.identity, inviterDeviceId)
    }

    /**
     * Completes a v2 account-less handover (DEVICE-EXCHANGE 1.60 section 81 item KB):
     * verifies the sealed box first, enrolls using the exact pre-generated `(deviceId, e2eKey)`, discards
     * `pairingCode`, checks item JY against a fresh directory snapshot, stores circle state, publishes
     * `circle-record-put`, and posts `notice-same-pc-joined`. Cleans up key/entry and sets item JK cooldown
     * on any failure.
     */
    suspend fun completeAccountlessHandover(
        preGeneratedDeviceId: String,
        response: CircleLocalHandoverResponse,
        inviterProgramLabel: String,
    ): CircleLocalJoinResult {
        val validated = parseV2JoinInputs(preGeneratedDeviceId, response)
        val self = validated?.let { E2eSelf(preGeneratedDeviceId, it.joinerKey.toCoreDeviceKey()) }
        val joined = if (validated != null && self != null) {
            CircleJoinBox.open(
                box = validated.box,
                contextRef = response.linkId,
                method = CircleJoinBox.METHOD_LOCAL,
                self = self,
                trustsSender = { deviceId, key ->
                    deviceId == response.inviterDeviceId && CircleCrypto.equal(key, validated.inviterKemRaw)
                },
                verifyProof = { _, proof -> proof == null },
            )
        } else {
            null
        }
        return when {
            validated == null || self == null -> failAccountless(preGeneratedDeviceId, null, "invalid-response")
            joined == null -> failAccountless(preGeneratedDeviceId, null, "verification-failed")
            else -> enrollAndFinishAccountless(
                preGeneratedDeviceId,
                response,
                validated,
                self,
                joined,
                inviterProgramLabel,
            )
        }
    }

    @Suppress("LongParameterList")
    private suspend fun enrollAndFinishAccountless(
        preGeneratedDeviceId: String,
        response: CircleLocalHandoverResponse,
        validated: V2JoinInputs,
        self: E2eSelf,
        joined: com.sza.core.exchange.circle.CircleJoined,
        inviterProgramLabel: String,
    ): CircleLocalJoinResult {
        val enrollOutcome = try {
            transport.enrollWithPreGeneratedKey(
                endpoint = validated.endpoint,
                login = validated.login,
                pairingCode = validated.pairingCode,
                certificateFingerprint = response.certificateFingerprint,
                fixedDeviceId = preGeneratedDeviceId,
            )
        } catch (error: IOException) {
            Timber.i(error, "Circle local handover v2: enroll failed")
            null
        } catch (error: GeneralSecurityException) {
            Timber.i(error, "Circle local handover v2: enroll security failure")
            null
        } catch (error: IllegalStateException) {
            error.rethrowIfCancellation()
            Timber.i(error, "Circle local handover v2: enroll unavailable")
            null
        }
        return when (enrollOutcome) {
            null -> failAccountless(preGeneratedDeviceId, null, "enroll-failed")
            !is DeviceExchangeEnrollResult.Enrolled ->
                failAccountless(preGeneratedDeviceId, null, enrollFailureReason(enrollOutcome))
            else -> finishAccountlessJoin(
                preGeneratedDeviceId = preGeneratedDeviceId,
                endpoint = validated.endpoint,
                login = validated.login,
                self = self,
                joined = joined,
                inviterProgramLabel = inviterProgramLabel,
            )
        }
    }

    @Suppress("LongParameterList")
    private suspend fun finishAccountlessJoin(
        preGeneratedDeviceId: String,
        endpoint: ExchangeEndpoint,
        login: String,
        self: E2eSelf,
        joined: com.sza.core.exchange.circle.CircleJoined,
        inviterProgramLabel: String,
    ): CircleLocalJoinResult {
        val host = endpoint.host.lowercase(Locale.ROOT)
        val expectedIdentity = "$host:${endpoint.port}/${login.lowercase(Locale.ROOT)}"
        val entry = accountsProvider().firstOrNull {
            it.deviceId == preGeneratedDeviceId && it.identity == expectedIdentity
        }
        val eligible = entry != null && entry.mayProduce && entry.takesPartInCircle
        val directory = if (eligible) transport.listDirectory(requireNotNull(entry)) else null
        val behind = directory != null && isBoxBehindDirectory(
            circleId = joined.identity.circleId,
            boxEpoch = joined.identity.epoch,
            selfDeviceId = requireNotNull(entry).deviceId,
            devices = directory.devices,
        )
        val linked = if (eligible && directory != null && !behind) {
            circleStore.state(requireNotNull(entry).deviceId).link(
                joined.identity,
                mapOf(joined.senderDeviceId to joined.senderKem),
            )
        } else {
            null
        }
        val stored = linked != null && circleStore.save(requireNotNull(entry).deviceId, linked)
        return when {
            entry == null -> failAccountless(preGeneratedDeviceId, null, "missing-enrolled-entry")
            !eligible -> failAccountless(preGeneratedDeviceId, entry, "unsupported-entry")
            directory == null -> failAccountless(preGeneratedDeviceId, entry, "directory-unavailable")
            behind -> failAccountless(preGeneratedDeviceId, entry, "box-behind")
            linked == null -> failAccountless(preGeneratedDeviceId, entry, "verification-failed")
            !stored -> failAccountless(preGeneratedDeviceId, entry, "not-stored")
            else -> {
                circleStore.clearKnownMembers(entry.deviceId)
                runBestEffortHandover("known-members seed skipped") {
                    circleMembership.refreshDirectoryMembers(entry, directory.devices)
                }
                publishAndNotifyJoined(entry, self, linked, joined.senderDeviceId, inviterProgramLabel)
            }
        }
    }

    private suspend fun parseV2JoinInputs(
        preGeneratedDeviceId: String,
        response: CircleLocalHandoverResponse,
    ): V2JoinInputs? {
        val endpoint = response.endpoint?.let(ExchangeEndpoint::parse)
        val login = response.login?.trim()
            ?.takeIf(DeviceExchangeAccountEntry::isValidLogin)
            ?.lowercase(Locale.ROOT)
        val pairingCode = CircleLocalHandoverContract.normalizePairingCode(response.pairingCode)
        val inviterKemRaw = CircleCrypto.decodeKem(response.inviterE2eKey)
        val joinerKey = e2eKeyStore.existing(preGeneratedDeviceId)
        val box = runCatching { JsonParser.parseString(response.joinBoxJson).asJsonObject }.getOrNull()
        val valid = response.formatVersion == CircleLocalHandoverContract.FORMAT_VERSION_V2 &&
            response.inviterDeviceId != preGeneratedDeviceId &&
            endpoint != null &&
            login != null &&
            pairingCode != null &&
            inviterKemRaw != null &&
            joinerKey != null &&
            box != null
        return if (valid) {
            V2JoinInputs(
                endpoint = requireNotNull(endpoint),
                login = requireNotNull(login),
                pairingCode = requireNotNull(pairingCode),
                inviterKemRaw = requireNotNull(inviterKemRaw),
                joinerKey = requireNotNull(joinerKey),
                box = requireNotNull(box),
            )
        } else {
            null
        }
    }

    private suspend fun failAccountless(
        preGeneratedDeviceId: String,
        enrolledEntry: DeviceExchangeAccountEntry?,
        reason: String,
    ): CircleLocalJoinResult.Failed {
        if (enrolledEntry != null) {
            runBestEffortHandover("cleanup account entry failed") { transport.removeAccountEntry(enrolledEntry) }
        }
        e2eKeyStore.forget(preGeneratedDeviceId)
        recordEnrollHandoverFailure()
        return CircleLocalJoinResult.Failed(reason)
    }

    private suspend fun resolveDirectory(entry: DeviceExchangeAccountEntry): DeviceExchangeDirectory? =
        transport.currentLiveDirectory(entry.identity) ?: transport.listDirectory(entry)

    /**
     * Reverses a same-phone join:
     * - When [targetDeviceId] is this device (joiner tapping `Undo`), sends `circle-secret:<E+1>` excluding
     *   self BEFORE `circle-record-put(null)` and `revoke(self)` (because revoking self first closes the
     *   stream needed to publish the rotation), then erases local circle state. Skips rotation while behind.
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
        return performUndoSelfJoin(entry, circleStore, e2eKeyStore, transport, directory, nowMs(), random)
    }

    internal fun scopeString(entry: DeviceExchangeAccountEntry): String =
        String(circleMembership.serverScope(entry), Charsets.UTF_8)

    private fun normalizeDisplayName(displayName: String, fallbackId: String): String =
        displayName.trim()
            .take(CircleLocalHandoverContract.MAX_DISPLAY_NAME_LENGTH)
            .ifEmpty { fallbackId.take(CircleLocalHandoverContract.MAX_DISPLAY_NAME_LENGTH) }

    companion object {
        const val REASON_REMOVED = "removed"
        private const val COOLDOWN_MINUTES = 10L
        private const val SECONDS_PER_MINUTE = 60L
        private const val MILLIS_PER_SECOND = 1_000L
        const val ENROLL_FAILURE_COOLDOWN_MS = COOLDOWN_MINUTES * SECONDS_PER_MINUTE * MILLIS_PER_SECOND

        private val HANDOVER_CAPABILITIES = listOf(
            SftpRendezvousDevice.CAPABILITY_E2E_V1,
            SftpRendezvousDevice.CAPABILITY_CIRCLE_V1,
        )

        /**
         * DEVICE-EXCHANGE 1.57 items JW/JX: true when this token is revoked or any non-removed peer in [devices]
         * carries the same `circle.id` on a higher epoch.
         */
        internal fun isBehindDirectory(
            state: CircleMembershipState,
            selfDeviceId: String,
            tokenRevoked: Boolean,
            devices: List<SftpRendezvousDevice>,
        ): Boolean = state.isBehind(
            directory = devices.map(CircleMembershipManager::toCoreDeviceRecord),
            selfId = selfDeviceId,
            tokenRevoked = tokenRevoked,
        )

        /**
         * DEVICE-EXCHANGE 1.57 item JY: delegates to [CircleHandover.isBehindDirectory].
         */
        internal fun isBoxBehindDirectory(
            circleId: String,
            boxEpoch: Long,
            selfDeviceId: String,
            devices: List<SftpRendezvousDevice>,
            removedDeviceIds: Set<String> = emptySet(),
        ): Boolean = CircleHandover.isBehindDirectory(
            candidate = CircleJoined(
                identity = com.sza.core.exchange.circle.CircleIdentity(circleId, ByteArray(0), boxEpoch),
                senderDeviceId = "",
                senderKem = "",
            ),
            selfId = selfDeviceId,
            directory = devices.map(CircleMembershipManager::toCoreDeviceRecord),
            removedDeviceIds = removedDeviceIds,
        )
    }
}

private fun validateLocalSealPreconditions(
    expectedScope: String,
    entry: DeviceExchangeAccountEntry,
    request: CircleLocalHandoverRequest,
): String? {
    val isV2 = request.formatVersion == CircleLocalHandoverContract.FORMAT_VERSION_V2
    return when {
        !entry.mayProduce || !entry.takesPartInCircle -> "unsupported-entry"
        request.joinerDeviceId == entry.deviceId -> "self-handover"
        request.formatVersion != CircleLocalHandoverContract.FORMAT_VERSION_V1 && !isV2 -> "unsupported-version"
        isV2 && !request.needsEnroll -> "missing-needs-enroll"
        isV2 && request.serverScope != null -> "unexpected-server-scope"
        !isV2 && request.needsEnroll -> "unexpected-needs-enroll"
        !isV2 && request.serverScope != null && request.serverScope != expectedScope -> "scope-mismatch"
        CircleCrypto.decodeKem(request.joinerE2eKey) == null -> "bad-e2e-key"
        else -> null
    }
}

private data class V2EnrollFields(
    val endpoint: String,
    val certificateFingerprint: String?,
    val login: String,
    val pairingCode: String,
)

private sealed interface V2EnrollPreparation {
    data class Ready(val fields: V2EnrollFields?) : V2EnrollPreparation
    data class Refused(val reason: String) : V2EnrollPreparation
}

private data class V2JoinInputs(
    val endpoint: ExchangeEndpoint,
    val login: String,
    val pairingCode: String,
    val inviterKemRaw: ByteArray,
    val joinerKey: com.sza.fastmediasorter.data.security.e2e.E2eDeviceKey,
    val box: JsonObject,
)

private suspend fun prepareV2Enroll(
    entry: DeviceExchangeAccountEntry,
    transport: CircleLocalHandoverTransport,
): V2EnrollPreparation {
    val endpoint = entry.publicEndpoint?.let(ExchangeEndpoint::parse)
        ?: ExchangeEndpoint.parse(entry.serverAddress())
    val login = entry.login.trim()
        .takeIf(DeviceExchangeAccountEntry::isValidLogin)
        ?.lowercase(Locale.ROOT)
    return when {
        endpoint == null -> V2EnrollPreparation.Refused("bad-endpoint")
        login == null -> V2EnrollPreparation.Refused("bad-login")
        else -> requestAndPackV2EnrollFields(entry, endpoint, login, transport)
    }
}

private suspend fun requestAndPackV2EnrollFields(
    entry: DeviceExchangeAccountEntry,
    endpoint: ExchangeEndpoint,
    login: String,
    transport: CircleLocalHandoverTransport,
): V2EnrollPreparation {
    val pairing = try {
        transport.requestPairingCode(entry)
    } catch (error: IOException) {
        Timber.i(error, "Circle local handover v2: pairing-request failed")
        null
    } catch (error: DeviceExchangeRefusedException) {
        Timber.i("Circle local handover v2: pairing-request refused reason=%s", error.reason)
        null
    } catch (error: IllegalStateException) {
        error.rethrowIfCancellation()
        Timber.i(error, "Circle local handover v2: pairing-request unavailable")
        null
    }
    val code = pairing?.code?.let(CircleLocalHandoverContract::normalizePairingCode)
    val fingerprint = entry.pinnedCertificate?.trim()?.takeIf {
        it.isNotEmpty() && ExchangeConnectionStringCodec.fingerprintBytes(it) != null
    }
    return when {
        pairing == null -> V2EnrollPreparation.Refused("pairing-request-failed")
        code == null -> V2EnrollPreparation.Refused("bad-pairing-code")
        else -> {
            PrivateDiagnosticValues.register(code)
            V2EnrollPreparation.Ready(
                V2EnrollFields(
                    endpoint = endpoint.toString(),
                    certificateFingerprint = fingerprint,
                    login = login,
                    pairingCode = code,
                ),
            )
        }
    }
}

@Suppress("LongParameterList")
private fun buildSealedHandoverResponse(
    entry: DeviceExchangeAccountEntry,
    request: CircleLocalHandoverRequest,
    callerAppLabel: String,
    identity: com.sza.core.exchange.circle.CircleIdentity,
    inviterKey: com.sza.fastmediasorter.data.security.e2e.E2eDeviceKey,
    enrollFields: V2EnrollFields?,
    nowMs: Long,
    random: E2eRandom,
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
        nowMs = nowMs,
        random = random,
    )
    return if (!DeviceExchangeFrameCodec.fitsCircleBoxBound(box)) {
        CircleLocalSealResult.Refused("box-too-large")
    } else {
        Timber.i(
            "Circle local handover v%d sealed for caller=%s link=%s",
            request.formatVersion,
            callerAppLabel.take(CircleLocalHandoverContract.MAX_DISPLAY_NAME_LENGTH),
            CircleLocalHandoverContract.hashLogId(linkId),
        )
        CircleLocalSealResult.Sealed(
            CircleLocalHandoverResponse(
                formatVersion = request.formatVersion,
                linkId = linkId,
                inviterDeviceId = entry.deviceId,
                inviterE2eKey = inviterCoreKey.kem,
                joinBoxJson = box.toString(),
                endpoint = enrollFields?.endpoint,
                certificateFingerprint = enrollFields?.certificateFingerprint,
                login = enrollFields?.login,
                pairingCode = enrollFields?.pairingCode,
            ),
        )
    }
}

private fun enrollFailureReason(result: DeviceExchangeEnrollResult): String = when (result) {
    is DeviceExchangeEnrollResult.Refused -> result.reason
    is DeviceExchangeEnrollResult.CertificateChanged -> "certificate-changed"
    is DeviceExchangeEnrollResult.CertificateNotNamed -> "certificate-not-named"
    is DeviceExchangeEnrollResult.CertificateUntrusted -> "certificate-untrusted"
    is DeviceExchangeEnrollResult.Unreachable -> "unreachable"
    is DeviceExchangeEnrollResult.NoAnswer -> "no-answer"
    is DeviceExchangeEnrollResult.Enrolled -> "enrolled"
}

private suspend fun runBestEffortHandover(label: String, action: suspend () -> Unit): Boolean = try {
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

@Suppress("LongParameterList")
private suspend fun performUndoSelfJoin(
    entry: DeviceExchangeAccountEntry,
    circleStore: DeviceExchangeCircleStore,
    e2eKeyStore: DeviceExchangeE2eKeyStore,
    transport: CircleLocalHandoverTransport,
    directory: List<SftpRendezvousDevice>,
    nowMs: Long,
    random: E2eRandom,
): CircleLocalUndoResult {
    val state = circleStore.existing(entry.deviceId)
    val identity = state?.identity?.takeIf { state.mode == CircleMode.PERSONAL }
    val selfKey = e2eKeyStore.existing(entry.deviceId)
    var rotatedEpoch: Long? = null
    var revoked = false

    if (identity != null && selfKey != null) {
        val self = E2eSelf(entry.deviceId, selfKey.toCoreDeviceKey())
        val mayRotate = state.mayGiveSecret(
            directory = directory.map(CircleMembershipManager::toCoreDeviceRecord),
            selfId = entry.deviceId,
            tokenRevoked = entry.revoked,
        )
        val recipients = if (mayRotate) {
            state.trusted
                .filterKeys { it != entry.deviceId && it !in state.removedDeviceIds }
                .entries
                .take(E2eSealedBox.MAX_RECIPIENTS)
                .mapNotNull { (id, kem) -> CircleCrypto.decodeKem(kem)?.let { E2eRecipient(id, it) } }
        } else {
            emptyList()
        }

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
                addProperty("issuedAt", CircleCrypto.rfc3339(nowMs))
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
                val sent = runBestEffortHandover("failed to publish secret rotation") {
                    transport.putCircleBox(entry, boxPut)
                }
                if (sent) rotatedEpoch = nextEpoch
            }
        }
        runBestEffortHandover("circle-record clear failed") { transport.putCircleRecord(entry, null) }
        revoked = runBestEffortHandover("self revoke failed") { transport.revokeDevice(entry, entry.deviceId) }
    }
    circleStore.forget(entry.deviceId)
    e2eKeyStore.forget(entry.deviceId)
    transport.retireOwnIdentity(entry)
    return CircleLocalUndoResult(
        rotatedToEpoch = rotatedEpoch,
        revoked = revoked,
        clearedLocalState = true,
    )
}

private class LiveHandoverTransport(
    private val accountClient: DeviceExchangeAccountClient,
    private val accounts: DeviceExchangeAccountRepository,
    private val manageAccounts: dagger.Lazy<ManageExchangeAccountsUseCase>,
    private val observeServerStatus: dagger.Lazy<ObserveExchangeServerStatusUseCase>,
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

    override suspend fun requestPairingCode(entry: DeviceExchangeAccountEntry): DeviceExchangePairingCode =
        accountClient.requestPairingCode(entry)

    override suspend fun listDirectory(entry: DeviceExchangeAccountEntry): DeviceExchangeDirectory? = try {
        accounts.directory(entry)
    } catch (error: IOException) {
        Timber.i(error, "Circle local handover: directory lookup failed")
        null
    } catch (error: DeviceExchangeRefusedException) {
        Timber.i("Circle local handover: directory lookup refused reason=%s", error.reason)
        null
    } catch (error: IllegalStateException) {
        error.rethrowIfCancellation()
        Timber.i(error, "Circle local handover: directory lookup unavailable")
        null
    }

    override fun currentLiveDirectory(identity: String): DeviceExchangeDirectory? =
        observeServerStatus.get().currentLiveDirectory(identity)

    override suspend fun enrollWithPreGeneratedKey(
        endpoint: ExchangeEndpoint,
        login: String,
        pairingCode: String,
        certificateFingerprint: String?,
        fixedDeviceId: String,
    ): DeviceExchangeEnrollResult = manageAccounts.get().signIn(
        endpoint = endpoint,
        login = login,
        secret = pairingCode,
        pairingCode = true,
        acceptedPin = certificateFingerprint,
        pinFromString = certificateFingerprint != null,
        fixedDeviceId = fixedDeviceId,
    )

    override suspend fun removeAccountEntry(entry: DeviceExchangeAccountEntry) {
        accounts.remove(entry)
    }

    override suspend fun retireOwnIdentity(entry: DeviceExchangeAccountEntry) {
        accounts.markEntryRevoked(entry)
    }
}
