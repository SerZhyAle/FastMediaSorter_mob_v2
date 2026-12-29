package com.sza.fastmediasorter.domain.exchange

import android.os.SystemClock
import com.sza.core.exchange.circle.CircleFrames
import com.sza.core.exchange.circle.CircleJoinVerdict
import com.sza.core.exchange.circle.CircleJoined
import com.sza.core.exchange.circle.CircleLink
import com.sza.core.exchange.circle.CircleLinkCodec
import com.sza.core.exchange.circle.CircleLinkFormatException
import com.sza.core.exchange.circle.CircleLinkInviter
import com.sza.core.exchange.circle.CircleLinkJoiner
import com.sza.core.exchange.circle.CircleMembershipState
import com.sza.core.exchange.circle.CircleMode
import com.sza.core.exchange.circle.CircleSas
import com.sza.core.exchange.circle.CircleSasApprover
import com.sza.core.exchange.circle.CircleSasJoiner
import com.sza.core.exchange.circle.CircleSasReveal
import com.sza.core.exchange.circle.CircleSasStart
import com.sza.core.exchange.directory.DeviceExchangeCircleRecord
import com.sza.core.exchange.e2e.E2eRandom
import com.sza.core.exchange.e2e.E2eSelf
import com.sza.fastmediasorter.core.di.ApplicationScope
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.core.notification.CircleJoinNotifier
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.remote.exchange.CircleMembershipManager
import com.sza.fastmediasorter.data.remote.exchange.CircleQueuedBox
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeAccountClient
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeCircleStore
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeE2eKeyStore
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeEnvelope
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeRefusedException
import com.sza.fastmediasorter.data.remote.exchange.ExchangeReceiverControlStreams
import com.sza.fastmediasorter.data.remote.exchange.toAppEnvelope
import com.sza.fastmediasorter.data.remote.exchange.toCoreDeviceKey
import com.sza.fastmediasorter.data.remote.sftp.anywhere.SftpServerTunnelManager
import com.sza.fastmediasorter.data.repository.DeviceExchangeAccountRepository
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.DeviceExchangePairingCode
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.io.IOException
import java.security.GeneralSecurityException
import java.text.ParseException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/** Parse outcome for an incoming `FMSLINK1:` QR payload or `.fmslink` file (section 4.1). */
sealed interface CircleLinkParseResult {
    data class Valid(val link: CircleLink) : CircleLinkParseResult
    data object Expired : CircleLinkParseResult
    data object UnsupportedVersion : CircleLinkParseResult
    data object Invalid : CircleLinkParseResult
}

/** One active incoming 6-digit SAS approval request shown on the already-linked approver device. */
data class PendingSasApproval(
    val entryIdentity: String,
    val sessionId: String,
    val joinerDeviceId: String,
    val joinerDeviceName: String,
    val joinerKem: String,
    val code: String,
)

/** Live state of an outgoing 6-digit SAS join attempt initiated by this device. */
sealed interface SasJoinerProgress {
    data object Idle : SasJoinerProgress
    data class WaitingForChallenge(val approverName: String) : SasJoinerProgress
    data class ShowingCode(val approverName: String, val code: String) : SasJoinerProgress
    data object Completed : SasJoinerProgress
    data class Aborted(val reason: String) : SasJoinerProgress
}

/** Created invite link ready to display as QR and save as a `.fmslink` file. */
data class CreatedCircleLink(
    val link: CircleLink,
    val encoded: String,
    val expiresAtUnix: Long,
) {
    // Secret until consumed or expired: never log the encoded string or linkSecret.
    override fun toString(): String =
        "CreatedCircleLink(linkHash=${CircleMembershipManager.hashLogId(link.linkId)}, expiresAtUnix=$expiresAtUnix)"
}

/** High-level events emitted when a peer joins or a link completes. */
sealed interface CircleLinkEvent {
    data class PeerJoined(val entryIdentity: String, val deviceId: String, val deviceName: String) : CircleLinkEvent
    data class SelfJoined(val entryIdentity: String) : CircleLinkEvent
}

/** Transport seam so [CircleLinkCoordinator] runs identically over live streams and JVM unit tests. */
interface CircleLinkTransport {
    suspend fun directory(entry: DeviceExchangeAccountEntry): List<SftpRendezvousDevice>
    suspend fun issuePairingCode(entry: DeviceExchangeAccountEntry): DeviceExchangePairingCode
    suspend fun sendRelay(entry: DeviceExchangeAccountEntry, envelope: DeviceExchangeEnvelope)
    suspend fun putJoinBox(entry: DeviceExchangeAccountEntry, envelope: DeviceExchangeEnvelope)
    suspend fun listBoxes(entry: DeviceExchangeAccountEntry, since: Long = 0L): List<CircleQueuedBox>
    suspend fun ackBox(entry: DeviceExchangeAccountEntry, boxId: String)
    suspend fun putCircleRecord(entry: DeviceExchangeAccountEntry, record: DeviceExchangeCircleRecord?)
}

/**
 * Coordinates the `circle-v1` link (`FMSLINK1:`) and 6-digit SAS commit-reveal handshakes, anti-brute-force
 * enforcement, incoming `circle-*` control-stream frames, and quiet coalesced join notifications
 * (`PERSONAL-ACCESS-CIRCLE-2026-12-26.md` sections 4, 5, 6, 7).
 */
@Suppress("LongParameterList", "TooManyFunctions")
@Singleton
class CircleLinkCoordinator internal constructor(
    private val tunnel: SftpServerTunnelManager?,
    private val receivers: ExchangeReceiverControlStreams?,
    private val circleStore: DeviceExchangeCircleStore,
    private val e2eKeyStore: DeviceExchangeE2eKeyStore,
    private val circleMembership: CircleMembershipManager,
    private val transport: CircleLinkTransport,
    private val notifier: CircleJoinNotifier?,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val monotonicMs: () -> Long,
    private val nowMs: () -> Long,
    private val random: E2eRandom = E2eRandom.secure,
) {

    @Inject
    constructor(
        tunnel: SftpServerTunnelManager,
        receivers: ExchangeReceiverControlStreams,
        accounts: DeviceExchangeAccountRepository,
        circleStore: DeviceExchangeCircleStore,
        e2eKeyStore: DeviceExchangeE2eKeyStore,
        circleMembership: CircleMembershipManager,
        accountClient: DeviceExchangeAccountClient,
        notifier: CircleJoinNotifier,
        @ApplicationScope scope: CoroutineScope,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
    ) : this(
        tunnel = tunnel,
        receivers = receivers,
        circleStore = circleStore,
        e2eKeyStore = e2eKeyStore,
        circleMembership = circleMembership,
        transport = LiveCircleLinkTransport(accounts, accountClient),
        notifier = notifier,
        scope = scope,
        ioDispatcher = ioDispatcher,
        monotonicMs = SystemClock::elapsedRealtime,
        nowMs = System::currentTimeMillis,
    )

    private val started = AtomicBoolean(false)
    private val inviters = ConcurrentHashMap<String, CircleLinkInviter>()
    private val approvers = ConcurrentHashMap<String, CircleSasApprover>()
    private val activeApproverEntries = ConcurrentHashMap<String, DeviceExchangeAccountEntry>()
    private val pendingLinkJoiners = ConcurrentHashMap<String, PendingLinkJoin>()
    private val activeSasJoiner = ConcurrentHashMap<String, ActiveSasJoin>()

    private val mutablePendingSasApproval = MutableStateFlow<PendingSasApproval?>(null)
    val pendingSasApproval: StateFlow<PendingSasApproval?> = mutablePendingSasApproval.asStateFlow()

    private val mutableSasJoinerProgress = MutableStateFlow<SasJoinerProgress>(SasJoinerProgress.Idle)
    val sasJoinerProgress: StateFlow<SasJoinerProgress> = mutableSasJoinerProgress.asStateFlow()

    private val mutableEvents = MutableSharedFlow<CircleLinkEvent>(extraBufferCapacity = EVENT_BUFFER)
    val events: SharedFlow<CircleLinkEvent> = mutableEvents.asSharedFlow()

    private data class PendingLinkJoin(
        val entry: DeviceExchangeAccountEntry,
        val link: CircleLink,
        val scope: ByteArray,
        val self: E2eSelf,
        val deferred: CompletableDeferred<CircleJoined?>,
    )

    private data class ActiveSasJoin(
        val entry: DeviceExchangeAccountEntry,
        val approverName: String,
        val joiner: CircleSasJoiner,
        val deferred: CompletableDeferred<CircleJoined?>,
    )

    /** Idempotent startup collecting `circle-*` control-stream events on IO. */
    fun start() {
        if (!started.compareAndSet(false, true)) return
        tunnel?.let { liveTunnel ->
            scope.launch(ioDispatcher) {
                liveTunnel.controlEvents.collect { envelope ->
                    val entry = liveTunnel.liveEntry ?: return@collect
                    handleControlEnvelope(entry, envelope)
                }
            }
        }
        receivers?.let { liveReceivers ->
            scope.launch(ioDispatcher) {
                liveReceivers.events.collect { event ->
                    handleControlEnvelope(event.entry, event.envelope)
                }
            }
        }
    }

    /** Parses a scanned `FMSLINK1:` string and validates expiry on current UTC seconds. */
    fun parseLinkText(text: String): CircleLinkParseResult = parseLink { CircleLinkCodec.decode(text) }

    /** Parses a `.fmslink` file (enforcing 4096-byte ceiling) and validates expiry. */
    fun parseLinkFile(bytes: ByteArray): CircleLinkParseResult = parseLink { CircleLinkCodec.decodeFile(bytes) }

    private fun parseLink(decoder: () -> CircleLink): CircleLinkParseResult = try {
        val link = decoder()
        if (link.isExpired(nowMs() / MILLIS_PER_SECOND)) {
            CircleLinkParseResult.Expired
        } else {
            CircleLinkParseResult.Valid(link)
        }
    } catch (error: CircleLinkFormatException) {
        if (error.unsupportedVersion) {
            CircleLinkParseResult.UnsupportedVersion
        } else {
            CircleLinkParseResult.Invalid
        }
    }

    /**
     * Generates a single-use `FMSLINK1:` invite for [entry], bootstrapping a new circle at epoch 1
     * if this device is not yet linked (`PERSONAL-ACCESS-CIRCLE-2026-12-26.md` sections 3.4 & 4.1).
     */
    suspend fun createInviteLink(entry: DeviceExchangeAccountEntry): CreatedCircleLink {
        if (!entry.takesPartInCircle) {
            throw DeviceExchangeRefusedException(DeviceExchangeEnvelope.REASON_UNSUPPORTED)
        }
        val self = requireSelf(entry.deviceId)
        ensureBootstrapped(entry, self)
        val pairing = transport.issuePairingCode(entry)
        val pairingExpiresUnix = pairing.expiresAt
            ?.let(::parseIsoInstantMs)
            ?.div(MILLIS_PER_SECOND)
        val endpoint = entry.publicEndpoint?.trim()?.takeIf(String::isNotEmpty)
            ?: formatEndpoint(entry.host, entry.port)
        val inviter = inviters.getOrPut(entry.identity) { CircleLinkInviter(monotonicMs, random) }
        val link = inviter.create(
            self = self,
            nowUnix = nowMs() / MILLIS_PER_SECOND,
            endpoint = endpoint,
            certificateFingerprint = entry.pinnedCertificate,
            login = entry.login,
            pairingCode = pairing.code,
            pairingCodeExpiresAtUnix = pairingExpiresUnix,
        )
        return CreatedCircleLink(
            link = link,
            encoded = CircleLinkCodec.encode(link),
            expiresAtUnix = link.expiresAtUnix,
        )
    }

    /**
     * Joiner path 1 (section 4.2 steps 2-4): sends `circle-join-request` with `linkSecret` possession proof,
     * awaits and verifies the HPKE Auth join box against the out-of-band `ik` pin, persists `PERSONAL` mode,
     * acknowledges the box, and publishes `circle-record-put`.
     */
    suspend fun completeLinkJoin(
        entry: DeviceExchangeAccountEntry,
        link: CircleLink,
        waitTimeoutMs: Long = JOIN_BOX_WAIT_MS,
    ): Boolean {
        if (link.isExpired(nowMs() / MILLIS_PER_SECOND)) return false
        val self = requireSelf(entry.deviceId)
        val scopeBytes = circleMembership.serverScope(entry)
        val deferred = CompletableDeferred<CircleJoined?>()
        pendingLinkJoiners[link.linkId] = PendingLinkJoin(entry, link, scopeBytes, self, deferred)
        return try {
            val requestFrame = CircleLinkJoiner.request(link, scopeBytes, self).toAppEnvelope()
            transport.sendRelay(entry, requestFrame)
            drainBoxes(entry)
            val joined = withTimeoutOrNull(waitTimeoutMs) { deferred.await() }
                ?: run {
                    drainBoxes(entry)
                    if (deferred.isCompleted) deferred.await() else null
                }
            joined != null
        } finally {
            pendingLinkJoiners.remove(link.linkId)
        }
    }

    /**
     * Joiner path 2 (section 5.1): initiates a 3-message commit-before-reveal 6-digit SAS session
     * with [approverDevice] and awaits confirmation + join box delivery.
     */
    suspend fun startSasJoin(
        entry: DeviceExchangeAccountEntry,
        approverDevice: SftpRendezvousDevice,
        waitTimeoutMs: Long = CircleSas.TTL_MS,
    ): Boolean {
        val self = requireSelf(entry.deviceId)
        val scopeBytes = circleMembership.serverScope(entry)
        val joiner = CircleSasJoiner(
            approverId = approverDevice.deviceId,
            scope = scopeBytes,
            self = self,
            monotonicMs = monotonicMs,
            random = random,
        )
        val deferred = CompletableDeferred<CircleJoined?>()
        activeSasJoiner[joiner.sessionId] = ActiveSasJoin(entry, approverDevice.deviceName, joiner, deferred)
        mutableSasJoinerProgress.value = SasJoinerProgress.WaitingForChallenge(approverDevice.deviceName)
        return try {
            transport.sendRelay(entry, joiner.start().toAppEnvelope())
            val joined = withTimeoutOrNull(waitTimeoutMs) { deferred.await() }
            if (joined != null) {
                mutableSasJoinerProgress.value = SasJoinerProgress.Completed
                true
            } else {
                if (mutableSasJoinerProgress.value !is SasJoinerProgress.Aborted) {
                    mutableSasJoinerProgress.value = SasJoinerProgress.Aborted(CircleSas.REASON_EXPIRED)
                }
                false
            }
        } finally {
            activeSasJoiner.remove(joiner.sessionId)
        }
    }

    fun resetSasJoinerProgress() {
        mutableSasJoinerProgress.value = SasJoinerProgress.Idle
    }

    /** Approver confirmed the 6 digits match: seals join box, admits joiner, posts coalesced quiet notice. */
    suspend fun confirmSasApproval(sessionId: String): Boolean {
        val prompt = mutablePendingSasApproval.value?.takeIf { it.sessionId == sessionId }
        val entry = prompt?.let { activeApproverEntries[it.entryIdentity] }
        val approver = prompt?.let { approvers[it.entryIdentity] }
        val current = entry?.let { circleStore.state(it.deviceId) }
        val identity = current?.identity?.takeIf { current.mode == CircleMode.PERSONAL }
        val box = if (approver != null && identity != null) {
            approver.confirm(sessionId, identity, nowMs())
        } else {
            null
        }
        val hasContext = prompt != null && entry != null
        return if (hasContext && current != null && box != null) {
            completeSasApproval(entry, prompt, current, box)
        } else {
            false
        }
    }

    private suspend fun completeSasApproval(
        entry: DeviceExchangeAccountEntry,
        prompt: PendingSasApproval,
        current: CircleMembershipState,
        box: com.google.gson.JsonObject,
    ): Boolean {
        val admitted = current.admit(prompt.joinerDeviceId, prompt.joinerKem)
        val saved = circleStore.save(entry.deviceId, admitted)
        if (saved) {
            val boxPut = CircleFrames.joinBoxPut(
                boxId = CircleMembershipManager.generateBoxId(random),
                contextRef = prompt.sessionId,
                toDeviceId = prompt.joinerDeviceId,
                box = box,
            ).toAppEnvelope()
            transport.putJoinBox(entry, boxPut)
            mutablePendingSasApproval.value = null
            notifier?.notifyDeviceJoined(entry.identity, prompt.joinerDeviceId, prompt.joinerDeviceName)
            mutableEvents.tryEmit(
                CircleLinkEvent.PeerJoined(entry.identity, prompt.joinerDeviceId, prompt.joinerDeviceName),
            )
        }
        return saved
    }

    /** Approver declined (or expired) the SAS prompt: sends `circle-sas-abort` and starts 60 s cooldown. */
    suspend fun declineSasApproval(sessionId: String, reason: String = CircleSas.REASON_DECLINED) {
        val prompt = mutablePendingSasApproval.value?.takeIf { it.sessionId == sessionId }
        if (prompt != null) mutablePendingSasApproval.value = null
        val entry = prompt?.let { activeApproverEntries[it.entryIdentity] }
        val abortFrame = prompt?.let { approvers[it.entryIdentity]?.decline(sessionId, reason) }
        if (entry != null && abortFrame != null) {
            runCatching { transport.sendRelay(entry, abortFrame.toAppEnvelope()) }
                .onFailure { it.rethrowIfCancellation() }
        }
    }

    /** Dispatches one incoming `circle-*` control-stream envelope. Visible internally for deterministic JVM tests. */
    internal suspend fun handleControlEnvelope(
        entry: DeviceExchangeAccountEntry,
        envelope: DeviceExchangeEnvelope,
    ) {
        when (envelope.type) {
            DeviceExchangeEnvelope.TYPE_WELCOME,
            DeviceExchangeEnvelope.TYPE_CIRCLE_BOX_ARRIVED,
            -> drainBoxes(entry)
            DeviceExchangeEnvelope.TYPE_CIRCLE_JOIN_REQUEST -> onJoinRequest(entry, envelope)
            DeviceExchangeEnvelope.TYPE_CIRCLE_SAS_START -> onSasStart(entry, envelope)
            DeviceExchangeEnvelope.TYPE_CIRCLE_SAS_ACCEPT -> onSasAccept(entry, envelope)
            DeviceExchangeEnvelope.TYPE_CIRCLE_SAS_REVEAL -> onSasReveal(entry, envelope)
            DeviceExchangeEnvelope.TYPE_CIRCLE_SAS_ABORT -> onSasAbort(envelope)
        }
    }

    private suspend fun onJoinRequest(entry: DeviceExchangeAccountEntry, envelope: DeviceExchangeEnvelope) {
        val linkId = envelope.string(KEY_LINK_ID)
        val proof = envelope.string(KEY_PROOF)
        val fromDeviceId = envelope.string(KEY_FROM_DEVICE_ID)
        val inviter = inviters[entry.identity]
        val state = circleStore.state(entry.deviceId)
        val identity = state.identity?.takeIf { state.mode == CircleMode.PERSONAL }
        val self = if (inviter != null && identity != null) requireSelfOrNull(entry.deviceId) else null
        val ready = linkId != null && proof != null && fromDeviceId != null
        val resolved = inviter != null && identity != null && self != null
        if (ready && resolved) {
            handleReadyJoinRequest(
                ReadyJoinRequest(
                    entry = entry,
                    linkId = requireNotNull(linkId),
                    proof = requireNotNull(proof),
                    fromDeviceId = requireNotNull(fromDeviceId),
                    inviter = inviter,
                    state = state,
                    identity = identity,
                    self = self,
                ),
            )
        }
    }

    private data class ReadyJoinRequest(
        val entry: DeviceExchangeAccountEntry,
        val linkId: String,
        val proof: String,
        val fromDeviceId: String,
        val inviter: CircleLinkInviter,
        val state: CircleMembershipState,
        val identity: com.sza.core.exchange.circle.CircleIdentity,
        val self: E2eSelf,
    )

    private suspend fun handleReadyJoinRequest(req: ReadyJoinRequest) {
        val joiner = fetchDirectorySafely(req.entry).firstOrNull { it.deviceId == req.fromDeviceId }
        val scopeBytes = circleMembership.serverScope(req.entry)
        when (
            val verdict = req.inviter.handle(
                linkId = req.linkId,
                proof = req.proof,
                joinerDeviceId = req.fromDeviceId,
                joinerKem = joiner?.e2eKem,
                joinerCapabilities = joiner?.capabilities.orEmpty(),
                identity = req.identity,
                scope = scopeBytes,
                self = req.self,
                nowMs = nowMs(),
            )
        ) {
            is CircleJoinVerdict.Accepted -> admitAndSendJoinBox(req, joiner, verdict.box)
            is CircleJoinVerdict.Rejected -> Timber.i(
                "CircleLinkCoordinator: join request rejected id=%s reason=%s",
                CircleMembershipManager.hashLogId(req.linkId),
                verdict.reason.name,
            )
        }
    }

    private suspend fun admitAndSendJoinBox(
        req: ReadyJoinRequest,
        joiner: SftpRendezvousDevice?,
        box: com.google.gson.JsonObject,
    ) {
        val joinerKem = joiner?.e2eKem
        val saved = joinerKem != null &&
            circleStore.save(req.entry.deviceId, req.state.admit(req.fromDeviceId, joinerKem))
        if (!saved) return
        val boxPut = CircleFrames.joinBoxPut(
            boxId = CircleMembershipManager.generateBoxId(random),
            contextRef = req.linkId,
            toDeviceId = req.fromDeviceId,
            box = box,
        ).toAppEnvelope()
        val uploaded = runCatching { transport.putJoinBox(req.entry, boxPut) }
            .onFailure { error ->
                error.rethrowIfCancellation()
                Timber.w(error, "CircleLinkCoordinator: failed to upload join box")
            }
            .isSuccess
        if (uploaded) {
            val deviceName = joiner.deviceName.ifBlank { req.fromDeviceId }
            notifier?.notifyDeviceJoined(req.entry.identity, req.fromDeviceId, deviceName)
            mutableEvents.tryEmit(CircleLinkEvent.PeerJoined(req.entry.identity, req.fromDeviceId, deviceName))
        }
    }

    private suspend fun onSasStart(entry: DeviceExchangeAccountEntry, envelope: DeviceExchangeEnvelope) {
        val sessionId = envelope.string(KEY_SESSION_ID)
        val commit = envelope.string(KEY_COMMIT)
        val fromDeviceId = envelope.string(KEY_FROM_DEVICE_ID)
        val state = circleStore.state(entry.deviceId)
        val personal = state.mode == CircleMode.PERSONAL && state.identity != null
        val self = if (personal && sessionId != null) requireSelfOrNull(entry.deviceId) else null
        val hasFields = sessionId != null && commit != null && fromDeviceId != null
        if (hasFields && self != null) {
            handleReadySasStart(entry, sessionId, commit, fromDeviceId, self)
        }
    }

    private suspend fun handleReadySasStart(
        entry: DeviceExchangeAccountEntry,
        sessionId: String,
        commit: String,
        fromDeviceId: String,
        self: E2eSelf,
    ) {
        val joiner = fetchDirectorySafely(entry).firstOrNull { it.deviceId == fromDeviceId }
        val scopeBytes = circleMembership.serverScope(entry)
        val approver = approvers.getOrPut(entry.identity) {
            CircleSasApprover(scopeBytes, self, monotonicMs, random)
        }
        activeApproverEntries[entry.identity] = entry
        when (
            val start = approver.onStart(
                fromDeviceId = fromDeviceId,
                sessionId = sessionId,
                commit = commit,
                joinerKem = joiner?.e2eKem,
                joinerCapabilities = joiner?.capabilities.orEmpty(),
            )
        ) {
            is CircleSasStart.Accept -> {
                runCatching { transport.sendRelay(entry, start.frame.toAppEnvelope()) }
                    .onFailure { error ->
                        error.rethrowIfCancellation()
                        Timber.w(error, "CircleLinkCoordinator: failed to send circle-sas-accept")
                    }
            }
            CircleSasStart.Ignored -> Timber.i(
                "CircleLinkCoordinator: SAS start ignored session=%s",
                CircleMembershipManager.hashLogId(sessionId),
            )
        }
    }

    private suspend fun onSasAccept(entry: DeviceExchangeAccountEntry, envelope: DeviceExchangeEnvelope) {
        val sessionId = envelope.string(KEY_SESSION_ID)
        val nonce = envelope.string(KEY_NONCE)
        val fromDeviceId = envelope.string(KEY_FROM_DEVICE_ID)
        val active = sessionId?.let { activeSasJoiner[it] }
        val hasFields = sessionId != null && nonce != null && fromDeviceId != null
        if (hasFields && active != null) {
            handleReadySasAccept(entry, sessionId, nonce, fromDeviceId, active)
        }
    }

    private suspend fun handleReadySasAccept(
        entry: DeviceExchangeAccountEntry,
        sessionId: String,
        nonce: String,
        fromDeviceId: String,
        active: ActiveSasJoin,
    ) {
        val directory = runCatching { transport.directory(entry) }
            .onFailure { it.rethrowIfCancellation() }
            .getOrDefault(emptyList())
        val approverDevice = directory.firstOrNull { it.deviceId == fromDeviceId }
        val reveal = active.joiner.onAccept(
            fromDeviceId = fromDeviceId,
            session = sessionId,
            nonce = nonce,
            listedKem = approverDevice?.e2eKem,
            listedCapabilities = approverDevice?.capabilities.orEmpty(),
        )
        val code = if (reveal != null) active.joiner.code else null
        if (reveal != null && code != null) {
            mutableSasJoinerProgress.value = SasJoinerProgress.ShowingCode(active.approverName, code)
            runCatching { transport.sendRelay(entry, reveal.toAppEnvelope()) }
                .onFailure { error ->
                    error.rethrowIfCancellation()
                    Timber.w(error, "CircleLinkCoordinator: failed to send circle-sas-reveal")
                }
        }
    }

    private suspend fun onSasReveal(entry: DeviceExchangeAccountEntry, envelope: DeviceExchangeEnvelope) {
        val sessionId = envelope.string(KEY_SESSION_ID)
        val nonce = envelope.string(KEY_NONCE)
        val fromDeviceId = envelope.string(KEY_FROM_DEVICE_ID)
        val approver = approvers[entry.identity]
        val hasFields = sessionId != null && nonce != null && fromDeviceId != null
        val result = if (hasFields && approver != null) {
            approver.onReveal(fromDeviceId, sessionId, nonce)
        } else {
            CircleSasReveal.Ignored
        }
        when (result) {
            is CircleSasReveal.Confirm -> recordPendingSasApproval(
                entry,
                requireNotNull(sessionId),
                requireNotNull(fromDeviceId),
                result.code,
            )
            is CircleSasReveal.Abort -> {
                runCatching { transport.sendRelay(entry, result.frame.toAppEnvelope()) }
                    .onFailure { it.rethrowIfCancellation() }
            }
            CircleSasReveal.Ignored -> Unit
        }
    }

    private suspend fun recordPendingSasApproval(
        entry: DeviceExchangeAccountEntry,
        sessionId: String,
        fromDeviceId: String,
        code: String,
    ) {
        val directory = runCatching { transport.directory(entry) }
            .onFailure { it.rethrowIfCancellation() }
            .getOrDefault(emptyList())
        val joiner = directory.firstOrNull { it.deviceId == fromDeviceId }
        val kem = joiner?.e2eKem
        if (joiner != null && kem != null) {
            mutablePendingSasApproval.value = PendingSasApproval(
                entryIdentity = entry.identity,
                sessionId = sessionId,
                joinerDeviceId = fromDeviceId,
                joinerDeviceName = joiner.deviceName.ifBlank { fromDeviceId },
                joinerKem = kem,
                code = code,
            )
        }
    }

    private fun onSasAbort(envelope: DeviceExchangeEnvelope) {
        val sessionId = envelope.string(KEY_SESSION_ID) ?: return
        val reason = envelope.string(KEY_REASON) ?: CircleSas.REASON_DECLINED
        activeSasJoiner.remove(sessionId)?.let { active ->
            mutableSasJoinerProgress.value = SasJoinerProgress.Aborted(reason)
            active.deferred.complete(null)
        }
        if (mutablePendingSasApproval.value?.sessionId == sessionId) {
            mutablePendingSasApproval.value = null
        }
    }

    internal suspend fun drainBoxes(entry: DeviceExchangeAccountEntry) {
        val boxes = if (entry.takesPartInCircle) {
            runCatching { transport.listBoxes(entry) }
                .onFailure { error ->
                    error.rethrowIfCancellation()
                    Timber.i(error, "CircleLinkCoordinator: circle-box-list skipped")
                }
                .getOrNull()
                .orEmpty()
        } else {
            emptyList()
        }
        if (boxes.isEmpty()) return

        val secretBoxes = boxes.filter { it.kind == CircleMembershipManager.KIND_SECRET }
        if (secretBoxes.isNotEmpty()) {
            runCatching { circleMembership.processSecretBoxes(entry, secretBoxes, nowMs()) }
                .onFailure { error ->
                    error.rethrowIfCancellation()
                    Timber.w(error, "CircleLinkCoordinator: processSecretBoxes failed")
                }
        }

        val joinBoxes = boxes.filter { it.kind == CircleMembershipManager.KIND_JOIN }
        for (queued in joinBoxes) {
            processJoinBox(entry, queued)
        }
    }

    private suspend fun processJoinBox(entry: DeviceExchangeAccountEntry, queued: CircleQueuedBox) {
        pendingLinkJoiners[queued.contextRef]?.let { pending ->
            val joined = CircleLinkJoiner.open(pending.link, queued.box, pending.scope, pending.self)
            if (joined != null && commitJoined(entry, joined, pending.self)) {
                runCatching { transport.ackBox(entry, queued.boxId) }
                    .onFailure { it.rethrowIfCancellation() }
                pending.deferred.complete(joined)
                mutableEvents.tryEmit(CircleLinkEvent.SelfJoined(entry.identity))
            }
            return
        }
        activeSasJoiner[queued.contextRef]?.let { active ->
            val self = requireSelfOrNull(entry.deviceId) ?: return
            val joined = active.joiner.open(queued.box)
            if (joined != null && commitJoined(entry, joined, self)) {
                runCatching { transport.ackBox(entry, queued.boxId) }
                    .onFailure { it.rethrowIfCancellation() }
                active.deferred.complete(joined)
                mutableEvents.tryEmit(CircleLinkEvent.SelfJoined(entry.identity))
            }
        }
    }

    private suspend fun commitJoined(
        entry: DeviceExchangeAccountEntry,
        joined: CircleJoined,
        self: E2eSelf,
    ): Boolean {
        val current = circleStore.state(entry.deviceId)
        val linked = current.link(joined.identity, mapOf(joined.senderDeviceId to joined.senderKem))
        if (!circleStore.save(entry.deviceId, linked)) return false
        val scopeBytes = circleMembership.serverScope(entry)
        val record = circleMembership.buildSelfRecord(linked, scopeBytes, self.deviceId, self.key.publicKey)
        runCatching { transport.putCircleRecord(entry, record) }
            .onFailure { error ->
                error.rethrowIfCancellation()
                Timber.i(error, "CircleLinkCoordinator: circle-record-put deferred after join")
            }
        return true
    }

    private suspend fun ensureBootstrapped(entry: DeviceExchangeAccountEntry, self: E2eSelf): CircleMembershipState {
        val current = circleStore.state(entry.deviceId)
        if (current.mode == CircleMode.PERSONAL && current.identity != null) return current
        val next = current.identity?.let { current.link(it, emptyMap()) }
            ?: CircleMembershipState.bootstrap(random)
        check(circleStore.save(entry.deviceId, next)) { "failed to persist bootstrapped circle" }
        val record = circleMembership.buildSelfRecord(
            state = next,
            scopeBytes = circleMembership.serverScope(entry),
            selfDeviceId = self.deviceId,
            selfKemRaw = self.key.publicKey,
        )
        transport.putCircleRecord(entry, record)
        return next
    }

    private suspend fun requireSelf(deviceId: String): E2eSelf {
        val key = e2eKeyStore.keyFor(deviceId)
            ?: throw DeviceExchangeRefusedException(DeviceExchangeEnvelope.REASON_UNAVAILABLE)
        return E2eSelf(deviceId, key.toCoreDeviceKey())
    }

    private suspend fun requireSelfOrNull(deviceId: String): E2eSelf? = try {
        requireSelf(deviceId)
    } catch (error: DeviceExchangeRefusedException) {
        Timber.i(error, "CircleLinkCoordinator: device E2E key unavailable")
        null
    }

    private suspend fun fetchDirectorySafely(entry: DeviceExchangeAccountEntry): List<SftpRendezvousDevice> = try {
        transport.directory(entry)
    } catch (_: IOException) {
        emptyList()
    } catch (_: GeneralSecurityException) {
        emptyList()
    } catch (error: IllegalStateException) {
        error.rethrowIfCancellation()
        emptyList()
    }

    private class LiveCircleLinkTransport(
        private val accounts: DeviceExchangeAccountRepository,
        private val client: DeviceExchangeAccountClient,
    ) : CircleLinkTransport {
        override suspend fun directory(entry: DeviceExchangeAccountEntry): List<SftpRendezvousDevice> =
            accounts.directory(entry).devices

        override suspend fun issuePairingCode(entry: DeviceExchangeAccountEntry): DeviceExchangePairingCode =
            accounts.issuePairingCode(entry)

        override suspend fun sendRelay(entry: DeviceExchangeAccountEntry, envelope: DeviceExchangeEnvelope) {
            client.sendCircleRelay(entry, envelope)
        }

        override suspend fun putJoinBox(entry: DeviceExchangeAccountEntry, envelope: DeviceExchangeEnvelope) {
            client.putCircleBox(entry, envelope)
        }

        override suspend fun listBoxes(entry: DeviceExchangeAccountEntry, since: Long): List<CircleQueuedBox> =
            CircleMembershipManager.parseQueuedBoxes(client.listCircleBoxes(entry, since))

        override suspend fun ackBox(entry: DeviceExchangeAccountEntry, boxId: String) {
            client.ackCircleBox(entry, boxId)
        }

        override suspend fun putCircleRecord(entry: DeviceExchangeAccountEntry, record: DeviceExchangeCircleRecord?) {
            client.putCircleRecord(entry, record)
        }
    }

    private companion object {
        const val EVENT_BUFFER = 16
        const val MILLIS_PER_SECOND = 1_000L
        const val JOIN_BOX_WAIT_MS = 20_000L
        const val KEY_LINK_ID = "linkId"
        const val KEY_PROOF = "proof"
        const val KEY_FROM_DEVICE_ID = "fromDeviceId"
        const val KEY_SESSION_ID = "sessionId"
        const val KEY_COMMIT = "commit"
        const val KEY_NONCE = "nonce"
        const val KEY_REASON = "reason"

        fun formatEndpoint(host: String, port: Int): String {
            val lower = host.trim().lowercase(Locale.ROOT)
            return if (':' in lower && !lower.startsWith("[")) "[$lower]:$port" else "$lower:$port"
        }

        fun parseIsoInstantMs(raw: String): Long? = try {
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT)
                .apply { timeZone = TimeZone.getTimeZone("UTC") }
                .parse(raw.trim())
                ?.time
        } catch (_: ParseException) {
            null
        }
    }
}
