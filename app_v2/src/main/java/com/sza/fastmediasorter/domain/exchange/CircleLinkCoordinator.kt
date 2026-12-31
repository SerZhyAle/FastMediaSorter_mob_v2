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
import com.sza.fastmediasorter.core.notification.JoinedCircleDeviceNotice
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.remote.exchange.CircleDirectorySyncResult
import com.sza.fastmediasorter.data.remote.exchange.CircleKnownMembers
import com.sza.fastmediasorter.data.remote.exchange.CircleMembershipManager
import com.sza.fastmediasorter.data.remote.exchange.CircleQueuedBox
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeAccountClient
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeChanged
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeCircleStore
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeDirectory
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeE2eKeyStore
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeEnvelope
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeNotEnrolledException
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeRefusedException
import com.sza.fastmediasorter.data.remote.exchange.ExchangeReceiverControlStreams
import com.sza.fastmediasorter.data.remote.exchange.toAppEnvelope
import com.sza.fastmediasorter.data.remote.exchange.toCoreDeviceKey
import com.sza.fastmediasorter.data.remote.sftp.anywhere.ExchangeCertificateChangedException
import com.sza.fastmediasorter.data.remote.sftp.anywhere.ExchangeCertificateUntrustedException
import com.sza.fastmediasorter.data.remote.sftp.anywhere.SftpServerTunnelManager
import com.sza.fastmediasorter.data.repository.DeviceExchangeAccountRepository
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.DeviceExchangePairingCode
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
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
    data object AlreadyUsed : CircleLinkParseResult
    data object UnsupportedVersion : CircleLinkParseResult
    data object Invalid : CircleLinkParseResult
}

/** Domain classification of server enrollment refusal reasons during link confirmation. */
enum class CircleLinkEnrollRefusal {
    USED_OR_EXPIRED,
    RATE_LIMITED,
    UNSUPPORTED,
    FAILED,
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
    private val onDevicesJoined: ((List<JoinedCircleDeviceNotice>) -> Unit)? = null,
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
        onDevicesJoined = { devices -> notifier.notifyDevicesJoined(devices) },
    )

    private val started = AtomicBoolean(false)
    private val inviters = ConcurrentHashMap<String, CircleLinkInviter>()
    private val approvers = ConcurrentHashMap<String, CircleSasApprover>()
    private val activeApproverEntries = ConcurrentHashMap<String, DeviceExchangeAccountEntry>()
    private val pendingLinkJoiners = ConcurrentHashMap<String, PendingLinkJoin>()
    private val activeSasJoiner = ConcurrentHashMap<String, ActiveSasJoin>()
    private val consumedJoinLinkIds = ConcurrentHashMap.newKeySet<String>()

    private val mutablePendingSasApproval = MutableStateFlow<PendingSasApproval?>(null)
    val pendingSasApproval: StateFlow<PendingSasApproval?> = mutablePendingSasApproval.asStateFlow()

    private val mutableSasJoinerProgress = MutableStateFlow<SasJoinerProgress>(SasJoinerProgress.Idle)
    val sasJoinerProgress: StateFlow<SasJoinerProgress> = mutableSasJoinerProgress.asStateFlow()

    private val mutableEvents = MutableSharedFlow<CircleLinkEvent>(extraBufferCapacity = EVENT_BUFFER)
    val events: SharedFlow<CircleLinkEvent> = mutableEvents.asSharedFlow()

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
            scope.launch(ioDispatcher) {
                liveTunnel.liveDirectory.collect { held ->
                    val devices = held?.directory?.devices ?: return@collect
                    val entry = liveTunnel.liveEntry?.takeIf { it.identity == held.identity } ?: return@collect
                    onDirectoryDevices(entry, devices)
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
    fun parseLinkText(text: String): CircleLinkParseResult =
        markConsumedIfUsed(parseLink(nowMs()) { CircleLinkCodec.decode(text) })

    /** Parses a `.fmslink` file (enforcing 4096-byte ceiling) and validates expiry. */
    fun parseLinkFile(bytes: ByteArray): CircleLinkParseResult =
        markConsumedIfUsed(parseLink(nowMs()) { CircleLinkCodec.decodeFile(bytes) })

    /** Returns true when [entry] is revoked or behind any non-removed same-circle peer in [devices]. */
    suspend fun isEntryBehind(
        entry: DeviceExchangeAccountEntry,
        devices: List<SftpRendezvousDevice>,
    ): Boolean = checkCoordinatorEntryBehind(circleStore, entry, devices)

    /** Returns true when an explicit re-join for [entry] must mint a fresh `(deviceId, e2eKey)` (1.63 item KC). */
    suspend fun requiresFreshIdentityForRejoin(entry: DeviceExchangeAccountEntry): Boolean =
        entry.revoked || circleStore.existing(entry.deviceId)?.identity != null

    /** Returns true when [link] is past its expiry timestamp on the current wall clock. */
    fun isLinkExpired(link: CircleLink): Boolean = link.isExpired(nowMs() / MILLIS_PER_SECOND)

    /** Returns true when [linkId] was already consumed by a completed join in this process. */
    fun isLinkConsumed(linkId: String): Boolean = linkId in consumedJoinLinkIds

    private fun markConsumedIfUsed(result: CircleLinkParseResult): CircleLinkParseResult =
        if (result is CircleLinkParseResult.Valid && result.link.linkId in consumedJoinLinkIds) {
            CircleLinkParseResult.AlreadyUsed
        } else {
            result
        }

    /**
     * Generates a single-use `FMSLINK1:` invite for [entry], bootstrapping a new circle at epoch 1
     * if this device is not yet linked (`PERSONAL-ACCESS-CIRCLE-2026-12-26.md` sections 3.4 & 4.1).
     */
    suspend fun createInviteLink(entry: DeviceExchangeAccountEntry): CreatedCircleLink {
        ensureEntryCanInvite(entry)
        val self = requireSelf(entry.deviceId)
        val currentState = circleStore.state(entry.deviceId)
        if (currentState.mode == CircleMode.PERSONAL && currentState.identity != null) {
            val directory = fetchDirectorySafely(transport, entry)
            if (!enforceNotBehind(entry, currentState, directory)) {
                throw DeviceExchangeRefusedException(DeviceExchangeEnvelope.REASON_UNAVAILABLE)
            }
        }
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
            sendJoinRelayWithRetry(transport, entry, requestFrame, link, deferred, nowMs)
            drainBoxes(entry)
            val joined = withTimeoutOrNull(waitTimeoutMs) { deferred.await() }
                ?: run {
                    drainBoxes(entry)
                    if (deferred.isCompleted) deferred.await() else null
                }
            if (joined != null) {
                consumedJoinLinkIds.add(link.linkId)
                true
            } else {
                false
            }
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
        val behindBlocked = if (entry != null && current != null && identity != null) {
            val directory = fetchDirectorySafely(transport, entry)
            !enforceNotBehind(entry, current, directory)
        } else {
            false
        }
        val box = if (!behindBlocked && approver != null && identity != null) {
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
        val saved = persistAndUploadSasJoinBox(
            circleStore,
            circleMembership,
            transport,
            random,
            entry,
            prompt,
            current,
            box,
            notifier,
            onDevicesJoined,
        )
        if (saved) {
            mutablePendingSasApproval.value = null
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
            DeviceExchangeEnvelope.TYPE_WELCOME -> {
                val directory = if (entry.takesPartInCircle) fetchDirectorySafely(transport, entry) else emptyList()
                if (directory.isNotEmpty()) {
                    onDirectoryDevices(entry, directory)
                }
                drainBoxes(entry)
            }
            DeviceExchangeEnvelope.TYPE_CIRCLE_BOX_ARRIVED -> drainBoxes(entry)
            DeviceExchangeEnvelope.TYPE_DIRECTORY ->
                onDirectoryDevices(entry, DeviceExchangeDirectory.from(envelope).devices)
            DeviceExchangeEnvelope.TYPE_CHANGED -> {
                val devices = DeviceExchangeChanged.from(envelope).devices
                if (devices.isNotEmpty()) onDirectoryDevices(entry, devices)
            }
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

    private suspend fun handleReadyJoinRequest(req: ReadyJoinRequest) {
        val directory = fetchDirectorySafely(transport, req.entry)
        if (!enforceNotBehind(req.entry, req.state, directory)) {
            Timber.i(
                "CircleLinkCoordinator: join request refused while behind id=%s",
                CircleMembershipManager.hashLogId(req.linkId),
            )
            return
        }
        val joiner = directory.firstOrNull { it.deviceId == req.fromDeviceId }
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
        val deviceName = persistAndUploadLinkJoinBox(
            circleStore,
            circleMembership,
            transport,
            random,
            req,
            joiner,
            box,
            notifier,
            onDevicesJoined,
        ) ?: return
        mutableEvents.tryEmit(CircleLinkEvent.PeerJoined(req.entry.identity, req.fromDeviceId, deviceName))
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
        val directory = fetchDirectorySafely(transport, entry)
        val state = circleStore.state(entry.deviceId)
        if (!enforceNotBehind(entry, state, directory)) {
            Timber.i(
                "CircleLinkCoordinator: SAS start refused while behind session=%s",
                CircleMembershipManager.hashLogId(sessionId),
            )
            return
        }
        val joiner = directory.firstOrNull { it.deviceId == fromDeviceId }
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
        resolvePendingSasApproval(transport, entry, sessionId, fromDeviceId, code)?.let {
            mutablePendingSasApproval.value = it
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

    internal suspend fun drainBoxes(
        entry: DeviceExchangeAccountEntry,
        refreshDirectory: Boolean = true,
        directorySnapshot: List<SftpRendezvousDevice>? = null,
    ) = drainQueuedBoxes(
        transport,
        circleMembership,
        entry,
        nowMs,
        refreshDirectory,
        directorySnapshot,
        ::processJoinBox,
    )

    private suspend fun onDirectoryDevices(
        entry: DeviceExchangeAccountEntry,
        devices: List<SftpRendezvousDevice>,
    ) {
        val state = circleStore.state(entry.deviceId)
        val isBehind = state.mode == CircleMode.PERSONAL &&
            state.isBehind(devices.map(CircleMembershipManager::toCoreDeviceRecord), entry.deviceId, entry.revoked)
        if (isBehind) {
            inviters[entry.identity]?.dropPending()
            abortActiveSas(entry)
        }
        val pinnedNew = syncDirectoryAndNotify(entry, devices, circleMembership, notifier, onDevicesJoined)
        if (pinnedNew || isBehind) {
            drainBoxes(entry, refreshDirectory = false, directorySnapshot = devices)
        }
    }

    private suspend fun enforceNotBehind(
        entry: DeviceExchangeAccountEntry,
        state: CircleMembershipState,
        directory: List<SftpRendezvousDevice>,
    ): Boolean = enforceCoordinatorNotBehind(entry, state, directory, inviters, approvers, transport) {
        if (mutablePendingSasApproval.value?.entryIdentity == entry.identity) {
            mutablePendingSasApproval.value = null
        }
    }

    private suspend fun abortActiveSas(entry: DeviceExchangeAccountEntry) {
        abortCoordinatorActiveSas(entry, approvers, transport) {
            if (mutablePendingSasApproval.value?.entryIdentity == entry.identity) {
                mutablePendingSasApproval.value = null
            }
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
    ): Boolean = commitJoinedMember(circleStore, circleMembership, transport, entry, joined, self)

    private suspend fun ensureBootstrapped(entry: DeviceExchangeAccountEntry, self: E2eSelf): CircleMembershipState =
        bootstrapCircleIfNeeded(circleStore, circleMembership, transport, entry, self, random)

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

    companion object {
        fun classifyEnrollRefusal(reason: String): CircleLinkEnrollRefusal = when (reason) {
            DeviceExchangeEnvelope.REASON_BAD_CREDENTIALS -> CircleLinkEnrollRefusal.USED_OR_EXPIRED
            DeviceExchangeEnvelope.REASON_RATE_LIMITED -> CircleLinkEnrollRefusal.RATE_LIMITED
            DeviceExchangeEnvelope.REASON_VERSION_UNSUPPORTED -> CircleLinkEnrollRefusal.UNSUPPORTED
            else -> CircleLinkEnrollRefusal.FAILED
        }
    }
}

private const val EVENT_BUFFER = 16
private const val MILLIS_PER_SECOND = 1_000L
private const val JOIN_BOX_WAIT_MS = 20_000L
private const val JOIN_RELAY_RETRY_DELAY_MS = 250L
private const val KEY_LINK_ID = "linkId"
private const val KEY_PROOF = "proof"
private const val KEY_FROM_DEVICE_ID = "fromDeviceId"
private const val KEY_SESSION_ID = "sessionId"
private const val KEY_COMMIT = "commit"
private const val KEY_NONCE = "nonce"
private const val KEY_REASON = "reason"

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

private fun isTransientRelayFailure(error: IOException): Boolean = when (error) {
    is DeviceExchangeRefusedException,
    is DeviceExchangeNotEnrolledException,
    is ExchangeCertificateUntrustedException,
    is ExchangeCertificateChangedException,
    -> false
    else -> true
}

private suspend fun sendJoinRelayWithRetry(
    transport: CircleLinkTransport,
    entry: DeviceExchangeAccountEntry,
    requestFrame: DeviceExchangeEnvelope,
    link: CircleLink,
    deferred: CompletableDeferred<CircleJoined?>,
    nowMs: () -> Long,
) {
    try {
        transport.sendRelay(entry, requestFrame)
    } catch (error: IOException) {
        retryJoinRelayOnce(transport, entry, requestFrame, link, deferred, nowMs, error)
    }
}

private suspend fun retryJoinRelayOnce(
    transport: CircleLinkTransport,
    entry: DeviceExchangeAccountEntry,
    requestFrame: DeviceExchangeEnvelope,
    link: CircleLink,
    deferred: CompletableDeferred<CircleJoined?>,
    nowMs: () -> Long,
    firstError: IOException,
) {
    if (deferred.isCompleted) return
    if (!isTransientRelayFailure(firstError) || link.isExpired(nowMs() / MILLIS_PER_SECOND)) {
        throw firstError
    }
    Timber.i(firstError, "CircleLinkCoordinator: link join relay dropped or timed out; retrying once")
    delay(JOIN_RELAY_RETRY_DELAY_MS)
    if (deferred.isCompleted) return
    if (link.isExpired(nowMs() / MILLIS_PER_SECOND)) {
        throw firstError
    }
    transport.sendRelay(entry, requestFrame)
}

private suspend fun resolvePendingSasApproval(
    transport: CircleLinkTransport,
    entry: DeviceExchangeAccountEntry,
    sessionId: String,
    fromDeviceId: String,
    code: String,
): PendingSasApproval? {
    val directory = runCatching { transport.directory(entry) }
        .onFailure { it.rethrowIfCancellation() }
        .getOrDefault(emptyList())
    val joiner = directory.firstOrNull { it.deviceId == fromDeviceId }
    val kem = joiner?.e2eKem
    return if (joiner != null && kem != null) {
        PendingSasApproval(
            entryIdentity = entry.identity,
            sessionId = sessionId,
            joinerDeviceId = fromDeviceId,
            joinerDeviceName = joiner.deviceName.ifBlank { fromDeviceId },
            joinerKem = kem,
            code = code,
        )
    } else {
        null
    }
}

private suspend fun drainQueuedBoxes(
    transport: CircleLinkTransport,
    circleMembership: CircleMembershipManager,
    entry: DeviceExchangeAccountEntry,
    nowMs: () -> Long,
    refreshDirectory: Boolean,
    directorySnapshot: List<SftpRendezvousDevice>?,
    onJoinBox: suspend (DeviceExchangeAccountEntry, CircleQueuedBox) -> Unit,
) {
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
        val directory = directorySnapshot ?: if (refreshDirectory) {
            fetchDirectorySafely(transport, entry)
        } else {
            emptyList()
        }
        runCatching {
            circleMembership.processSecretBoxes(
                entry = entry,
                boxes = secretBoxes,
                nowMs = nowMs(),
                directory = directory,
            )
        }.onFailure { error ->
            error.rethrowIfCancellation()
            Timber.w(error, "CircleLinkCoordinator: processSecretBoxes failed")
        }
    }

    val joinBoxes = boxes.filter { it.kind == CircleMembershipManager.KIND_JOIN }
    for (queued in joinBoxes) {
        onJoinBox(entry, queued)
    }
}

private fun ensureEntryCanInvite(entry: DeviceExchangeAccountEntry) {
    when {
        entry.revoked -> throw DeviceExchangeRefusedException(DeviceExchangeEnvelope.REASON_UNAVAILABLE)
        !entry.takesPartInCircle -> throw DeviceExchangeRefusedException(DeviceExchangeEnvelope.REASON_UNSUPPORTED)
    }
}

private suspend fun checkCoordinatorEntryBehind(
    circleStore: DeviceExchangeCircleStore,
    entry: DeviceExchangeAccountEntry,
    devices: List<SftpRendezvousDevice>,
): Boolean {
    val state = if (!entry.revoked) circleStore.existing(entry.deviceId) else null
    return entry.revoked || (
        state != null && state.mode == CircleMode.PERSONAL && state.isBehind(
            directory = devices.map(CircleMembershipManager::toCoreDeviceRecord),
            selfId = entry.deviceId,
            tokenRevoked = false,
        )
        )
}

@Suppress("LongParameterList")
private suspend fun enforceCoordinatorNotBehind(
    entry: DeviceExchangeAccountEntry,
    state: CircleMembershipState,
    directory: List<SftpRendezvousDevice>,
    inviters: ConcurrentHashMap<String, CircleLinkInviter>,
    approvers: ConcurrentHashMap<String, CircleSasApprover>,
    transport: CircleLinkTransport,
    clearPendingPrompt: () -> Unit,
): Boolean {
    val allowed = state.mayGiveSecret(
        directory = directory.map(CircleMembershipManager::toCoreDeviceRecord),
        selfId = entry.deviceId,
        tokenRevoked = entry.revoked,
    )
    if (!allowed) {
        inviters[entry.identity]?.dropPending()
        abortCoordinatorActiveSas(entry, approvers, transport, clearPendingPrompt)
    }
    return allowed
}

private suspend fun abortCoordinatorActiveSas(
    entry: DeviceExchangeAccountEntry,
    approvers: ConcurrentHashMap<String, CircleSasApprover>,
    transport: CircleLinkTransport,
    clearPendingPrompt: () -> Unit,
) {
    val abortFrame = approvers[entry.identity]?.abortActive()
    clearPendingPrompt()
    if (abortFrame != null) {
        runCatching { transport.sendRelay(entry, abortFrame.toAppEnvelope()) }
            .onFailure { it.rethrowIfCancellation() }
    }
}

private fun parseLink(nowMs: Long, decoder: () -> CircleLink): CircleLinkParseResult = try {
    val link = decoder()
    if (link.isExpired(nowMs / MILLIS_PER_SECOND)) {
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

private suspend fun fetchDirectorySafely(
    transport: CircleLinkTransport,
    entry: DeviceExchangeAccountEntry,
): List<SftpRendezvousDevice> = try {
    transport.directory(entry)
} catch (_: IOException) {
    emptyList()
} catch (_: GeneralSecurityException) {
    emptyList()
} catch (error: IllegalStateException) {
    error.rethrowIfCancellation()
    emptyList()
}

private suspend fun refreshDirectorySafely(
    transport: CircleLinkTransport,
    circleMembership: CircleMembershipManager,
    entry: DeviceExchangeAccountEntry,
) {
    if (!entry.takesPartInCircle) return
    val directory = fetchDirectorySafely(transport, entry)
    if (directory.isNotEmpty()) {
        runCatching { circleMembership.refreshDirectoryMembers(entry, directory) }
            .onFailure { error ->
                error.rethrowIfCancellation()
                Timber.i(error, "CircleLinkCoordinator: circle member refresh skipped")
            }
    }
}

@Suppress("LongParameterList")
private suspend fun persistAndUploadSasJoinBox(
    circleStore: DeviceExchangeCircleStore,
    circleMembership: CircleMembershipManager,
    transport: CircleLinkTransport,
    random: E2eRandom,
    entry: DeviceExchangeAccountEntry,
    prompt: PendingSasApproval,
    current: CircleMembershipState,
    box: com.google.gson.JsonObject,
    notifier: CircleJoinNotifier?,
    onDevicesJoined: ((List<JoinedCircleDeviceNotice>) -> Unit)?,
): Boolean {
    val admitted = current.admit(prompt.joinerDeviceId, prompt.joinerKem)
    val saved = circleStore.save(entry.deviceId, admitted)
    if (saved) {
        circleMembership.clearPendingEviction(entry.deviceId, prompt.joinerDeviceId)
        circleMembership.pinTrustedPeer(entry.deviceId, prompt.joinerDeviceId, prompt.joinerKem)
        val boxPut = CircleFrames.joinBoxPut(
            boxId = CircleMembershipManager.generateBoxId(random),
            contextRef = prompt.sessionId,
            toDeviceId = prompt.joinerDeviceId,
            box = box,
        ).toAppEnvelope()
        transport.putJoinBox(entry, boxPut)
        val circleId = current.identity?.circleId
        val isNew = circleId == null ||
            circleMembership.recordAdmittedMember(entry.deviceId, circleId, prompt.joinerDeviceId)
        if (isNew) {
            dispatchJoinedNotice(
                listOf(JoinedCircleDeviceNotice(entry.identity, prompt.joinerDeviceId, prompt.joinerDeviceName)),
                notifier,
                onDevicesJoined,
            )
        }
    }
    return saved
}

@Suppress("LongParameterList")
private suspend fun persistAndUploadLinkJoinBox(
    circleStore: DeviceExchangeCircleStore,
    circleMembership: CircleMembershipManager,
    transport: CircleLinkTransport,
    random: E2eRandom,
    req: ReadyJoinRequest,
    joiner: SftpRendezvousDevice?,
    box: com.google.gson.JsonObject,
    notifier: CircleJoinNotifier?,
    onDevicesJoined: ((List<JoinedCircleDeviceNotice>) -> Unit)?,
): String? {
    val joinerKem = joiner?.e2eKem
    val saved = joinerKem != null &&
        circleStore.save(req.entry.deviceId, req.state.admit(req.fromDeviceId, joinerKem))
    if (!saved) return null
    circleMembership.clearPendingEviction(req.entry.deviceId, req.fromDeviceId)
    circleMembership.pinTrustedPeer(req.entry.deviceId, req.fromDeviceId, requireNotNull(joinerKem))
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
    return if (uploaded) {
        val deviceName = joiner.deviceName.ifBlank { req.fromDeviceId }
        val isNew = circleMembership.recordAdmittedMember(
            req.entry.deviceId,
            req.identity.circleId,
            req.fromDeviceId,
        )
        if (isNew) {
            dispatchJoinedNotice(
                listOf(JoinedCircleDeviceNotice(req.entry.identity, req.fromDeviceId, deviceName)),
                notifier,
                onDevicesJoined,
            )
        }
        deviceName
    } else {
        null
    }
}

private fun dispatchJoinedNotice(
    devices: List<JoinedCircleDeviceNotice>,
    notifier: CircleJoinNotifier?,
    onDevicesJoined: ((List<JoinedCircleDeviceNotice>) -> Unit)?,
) {
    if (devices.isEmpty()) return
    val hook = onDevicesJoined
    if (hook != null) {
        hook(devices)
    } else {
        notifier?.notifyDevicesJoined(devices)
    }
}

private suspend fun syncDirectoryAndNotify(
    entry: DeviceExchangeAccountEntry,
    devices: List<SftpRendezvousDevice>,
    circleMembership: CircleMembershipManager,
    notifier: CircleJoinNotifier?,
    onDevicesJoined: ((List<JoinedCircleDeviceNotice>) -> Unit)?,
): Boolean {
    if (!entry.takesPartInCircle || devices.isEmpty()) return false
    val sync = runCatching { circleMembership.syncDirectoryMembers(entry, devices) }
        .onFailure { error ->
            error.rethrowIfCancellation()
            Timber.i(error, "CircleLinkCoordinator: circle member refresh skipped")
        }
        .getOrDefault(CircleDirectorySyncResult(pinnedNew = false, newlyJoined = emptyList()))
    if (sync.newlyJoined.isNotEmpty()) {
        dispatchJoinedNotice(
            sync.newlyJoined.map { device ->
                JoinedCircleDeviceNotice(
                    entryIdentity = entry.identity,
                    deviceId = device.deviceId,
                    deviceName = device.deviceName.ifBlank { device.deviceId },
                )
            },
            notifier,
            onDevicesJoined,
        )
    }
    return sync.pinnedNew
}

@Suppress("LongParameterList")
private suspend fun bootstrapCircleIfNeeded(
    circleStore: DeviceExchangeCircleStore,
    circleMembership: CircleMembershipManager,
    transport: CircleLinkTransport,
    entry: DeviceExchangeAccountEntry,
    self: E2eSelf,
    random: E2eRandom,
): CircleMembershipState {
    val current = circleStore.state(entry.deviceId)
    if (current.mode == CircleMode.PERSONAL && current.identity != null) return current
    val isFreshBootstrap = current.identity == null
    val next = current.identity?.let { current.link(it, emptyMap()) }
        ?: CircleMembershipState.bootstrap(random)
    check(circleStore.save(entry.deviceId, next)) { "failed to persist bootstrapped circle" }
    val circleId = next.identity?.circleId
    if (isFreshBootstrap && circleId != null) {
        circleStore.saveKnownMembers(
            entry.deviceId,
            CircleKnownMembers(circleId = circleId, seeded = true, memberDeviceIds = emptySet()),
        )
    } else {
        circleStore.clearKnownMembers(entry.deviceId)
    }
    val record = circleMembership.buildSelfRecord(
        state = next,
        scopeBytes = circleMembership.serverScope(entry),
        selfDeviceId = self.deviceId,
        selfKemRaw = self.key.publicKey,
    )
    transport.putCircleRecord(entry, record)
    return next
}

@Suppress("LongParameterList")
private suspend fun commitJoinedMember(
    circleStore: DeviceExchangeCircleStore,
    circleMembership: CircleMembershipManager,
    transport: CircleLinkTransport,
    entry: DeviceExchangeAccountEntry,
    joined: CircleJoined,
    self: E2eSelf,
): Boolean {
    val current = circleStore.state(entry.deviceId)
    val linked = current.link(joined.identity, mapOf(joined.senderDeviceId to joined.senderKem))
    if (!circleStore.save(entry.deviceId, linked)) return false
    circleStore.clearKnownMembers(entry.deviceId)
    val scopeBytes = circleMembership.serverScope(entry)
    val record = circleMembership.buildSelfRecord(linked, scopeBytes, self.deviceId, self.key.publicKey)
    runCatching { transport.putCircleRecord(entry, record) }
        .onFailure { error ->
            error.rethrowIfCancellation()
            Timber.i(error, "CircleLinkCoordinator: circle-record-put deferred after join")
        }
    refreshDirectorySafely(transport, circleMembership, entry)
    return true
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

private fun formatEndpoint(host: String, port: Int): String {
    val lower = host.trim().lowercase(Locale.ROOT)
    return if (':' in lower && !lower.startsWith("[")) "[$lower]:$port" else "$lower:$port"
}

private fun parseIsoInstantMs(raw: String): Long? = try {
    SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT)
        .apply { timeZone = TimeZone.getTimeZone("UTC") }
        .parse(raw.trim())
        ?.time
} catch (_: ParseException) {
    null
}
