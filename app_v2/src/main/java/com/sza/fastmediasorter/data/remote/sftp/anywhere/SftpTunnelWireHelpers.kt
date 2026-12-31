package com.sza.fastmediasorter.data.remote.sftp.anywhere

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.sza.fastmediasorter.core.network.isExpectedOfflineIo
import com.sza.fastmediasorter.data.broadcast.exchange.BroadcastAnnounceTrace
import com.sza.fastmediasorter.data.broadcast.exchange.BroadcastTunnelTls
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeAccountClient
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeDirectoryState
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeEnvelope
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeNotEnrolledException
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeRefusedException
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeSession
import com.sza.fastmediasorter.data.remote.exchange.ExchangeBroadcastPublication
import com.sza.fastmediasorter.data.remote.exchange.ExchangeControlRequestGate
import com.sza.fastmediasorter.data.remote.exchange.ExchangeKeepalivePacer
import com.sza.fastmediasorter.data.remote.exchange.ExchangeLocalFailureClassifier
import com.sza.fastmediasorter.data.remote.exchange.ExchangeNotesEnvelopes
import com.sza.fastmediasorter.data.remote.exchange.ExchangeReconnectBackoff
import com.sza.fastmediasorter.data.security.e2e.E2eRecipient
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.ExchangeCheckLadder
import com.sza.fastmediasorter.domain.model.ExchangeCheckRoute
import com.sza.fastmediasorter.domain.model.ExchangeLocalFailure
import com.sza.fastmediasorter.domain.model.ExchangeMessage
import com.sza.fastmediasorter.domain.model.ExchangeStreamHealth
import com.sza.fastmediasorter.domain.model.SftpRendezvousResource
import com.sza.fastmediasorter.domain.model.SftpTunnelState
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import javax.net.ssl.SSLContext

internal const val TUNNEL_LOOPBACK = "127.0.0.1"
internal const val TUNNEL_KEY_RESOURCE = "resource"
internal const val TUNNEL_KEY_BROADCAST = "broadcast"
internal const val TUNNEL_KEY_MAX_LISTENERS = "maxListeners"
internal const val TUNNEL_KEY_VERIFIERS = "verifiers"
internal const val TUNNEL_KEY_PUBLIC_PORT = "publicPort"
internal const val TUNNEL_KEY_OFFLINE_REASON = "offlineReason"
internal const val TUNNEL_MILLIS_PER_SECOND = 1_000L
internal const val TUNNEL_BUFFER_SIZE = 32 * 1024
internal const val TUNNEL_EVENT_BUFFER = 16
internal const val TUNNEL_LOGGED_ID_CHARS = 8

internal val TUNNEL_FORWARDED_TYPES = setOf(
    DeviceExchangeEnvelope.TYPE_DIRECTORY,
    DeviceExchangeEnvelope.TYPE_CAST_OFFER,
    DeviceExchangeEnvelope.TYPE_CAST_RESULT,
    DeviceExchangeEnvelope.TYPE_CAST_STOP,
    ExchangeNotesEnvelopes.TYPE_NOTES_CHANGED,
    DeviceExchangeEnvelope.TYPE_COMMAND_REQUEST,
    DeviceExchangeEnvelope.TYPE_COMMAND_RESULT,
    DeviceExchangeEnvelope.TYPE_SCHEDULE_REQUEST,
    DeviceExchangeEnvelope.TYPE_SCHEDULE_RESULT,
    DeviceExchangeEnvelope.TYPE_FILE_ARRIVED,
    DeviceExchangeEnvelope.TYPE_CIRCLE_BOX_ARRIVED,
    DeviceExchangeEnvelope.TYPE_CIRCLE_JOIN_REQUEST,
    DeviceExchangeEnvelope.TYPE_CIRCLE_SAS_START,
    DeviceExchangeEnvelope.TYPE_CIRCLE_SAS_ACCEPT,
    DeviceExchangeEnvelope.TYPE_CIRCLE_SAS_REVEAL,
    DeviceExchangeEnvelope.TYPE_CIRCLE_SAS_ABORT,
)
internal val TUNNEL_KEEPALIVE = DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_KEEPALIVE)
internal val TUNNEL_LIST = DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_LIST)
internal val TUNNEL_SUBSCRIBE = DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_SUBSCRIBE)
internal val TUNNEL_BYE = DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_BYE)
internal val TUNNEL_GRANT_REFUSALS = setOf(
    DeviceExchangeEnvelope.REASON_UNAVAILABLE,
    DeviceExchangeEnvelope.REASON_NOT_PERMITTED,
)
internal val TUNNEL_PERMANENT_REFUSALS = setOf(
    DeviceExchangeEnvelope.REASON_BAD_CREDENTIALS,
    DeviceExchangeEnvelope.REASON_DEVICE_REVOKED,
    DeviceExchangeEnvelope.REASON_TLS_REQUIRED,
    DeviceExchangeEnvelope.REASON_VERSION_UNSUPPORTED,
    DeviceExchangeEnvelope.REASON_ID_COLLISION,
)

private val tunnelAlwaysOnlineFlow = MutableStateFlow(true)
private val tunnelNoSignalFlow = MutableStateFlow(0L)
internal val TUNNEL_ALWAYS_ONLINE: StateFlow<Boolean> = tunnelAlwaysOnlineFlow
internal val TUNNEL_NO_SIGNAL: StateFlow<Long> = tunnelNoSignalFlow

internal data class ShareTarget(val localPort: Int, val hosts: List<String>)

/** A control stream taken off for its farewell, with the streams to close once the farewell is written. */
internal class Detached(val control: LiveControl, val others: List<Closeable>)

internal data class SentGrant(val grantId: String, val broadcast: Boolean)

internal data class SessionOutcome(
    val wasWelcomed: Boolean = false,
    val stableSession: Boolean = false,
    val sessionReplaced: Boolean = false,
    val terminalState: SftpTunnelState? = null,
)

internal class LiveControl(
    val session: DeviceExchangeSession,
    val connectedSinceMillis: Long = System.currentTimeMillis(),
) {
    val requestGate = ExchangeControlRequestGate(session)

    @Volatile
    var resourceId: String? = null

    @Volatile
    var record: SftpRendezvousResource? = null

    @Volatile
    var serverSeals: Boolean = false

    @Volatile
    var serverCommands: Boolean = false
    var serverSchedule: Boolean = false

    val directoryLock = Mutex()
    val grantLock = Mutex()

    @Volatile
    var directory: DeviceExchangeDirectoryState? = null

    @Volatile
    var recipientsKey: String? = null

    @Volatile
    var entry: DeviceExchangeAccountEntry? = null

    @Volatile
    var grantAudience: Map<String, List<E2eRecipient>>? = null

    @Volatile
    var grantKey: String? = null

    @Volatile
    var broadcastKey: String? = null

    @Volatile
    var broadcastId: String? = null

    fun announces(publication: ExchangeBroadcastPublication?): Boolean =
        publication != null && publication.record.broadcastId == broadcastId

    fun dropCollidedStart(wire: MutableStateFlow<SftpServerTunnelManager.BroadcastWire>): Boolean = synchronized(this) {
        val id = broadcastId?.takeIf { wire.value == SftpServerTunnelManager.BroadcastWire.Sent(it) }
        if (id != null) {
            broadcastId = null
            wire.value = SftpServerTunnelManager.BroadcastWire.Collided(id)
        }
        id != null
    }

    private val unanswered = ArrayDeque<SentGrant>()

    @Synchronized
    fun grantSent(grantId: String, broadcast: Boolean) {
        unanswered.addLast(SentGrant(grantId, broadcast))
    }

    @Synchronized
    fun grantAnswered(grantId: String) {
        unanswered.indexOfFirst { it.grantId == grantId }.takeIf { it >= 0 }?.let(unanswered::removeAt)
    }

    @Synchronized
    fun oldestUnanswered(): SentGrant? = unanswered.removeFirstOrNull()
}

internal suspend fun awaitTunnelReconnect(
    outcome: SessionOutcome,
    backoff: ExchangeReconnectBackoff,
    wakeBefore: Long,
    wakeNow: Long,
    internetAvailable: StateFlow<Boolean>,
    manualWake: StateFlow<Long>,
    networkReconnectSignal: StateFlow<Long>,
) {
    if (!outcome.wasWelcomed && wakeNow != wakeBefore) {
        backoff.reset()
        Timber.i("SftpServerTunnelManager: control stream woken during failed attempt, retrying now")
        return
    }
    val delayMs = when {
        outcome.sessionReplaced -> backoff.onSessionReplaced()
        outcome.wasWelcomed && outcome.stableSession ->
            backoff.onDisconnect(ExchangeKeepalivePacer.STABLE_SESSION_MS, null)
        else -> backoff.onDisconnect(0L, null)
    }
    val sinceToken = if (outcome.wasWelcomed) wakeNow else wakeBefore
    Timber.i("SftpServerTunnelManager: control stream reopens in %d ms", delayMs)
    val woken = awaitTunnelBackoffOrWake(delayMs, sinceToken, internetAvailable, manualWake, networkReconnectSignal)
    if (woken) backoff.reset()
}

private suspend fun awaitTunnelBackoffOrWake(
    backoffMs: Long,
    sinceToken: Long,
    internetAvailable: StateFlow<Boolean>,
    manualWake: StateFlow<Long>,
    networkReconnectSignal: StateFlow<Long>,
): Boolean {
    val woken = withTimeoutOrNull(backoffMs) {
        merge(
            internetAvailable.filter { !it }.map { false },
            manualWake.combine(networkReconnectSignal) { manual, net -> manual + net }
                .filter { it != sinceToken }
                .map { true },
        ).first()
    }
    if (woken == true) {
        Timber.i("SftpServerTunnelManager: backoff interrupted by foreground/network wake, reopening now")
    }
    return woken == true
}

internal class TunnelFailureChannels(
    private val wireFlow: MutableStateFlow<SftpServerTunnelManager.BroadcastWire>,
    private val stateFlow: MutableStateFlow<SftpTunnelState>,
    private val streamHealthFlow: MutableStateFlow<Pair<String, ExchangeStreamHealth>?>,
) {
    fun setWire(value: SftpServerTunnelManager.BroadcastWire) {
        wireFlow.value = value
    }

    fun setState(value: SftpTunnelState) {
        stateFlow.value = value
    }

    fun setStreamHealth(value: Pair<String, ExchangeStreamHealth>?) {
        streamHealthFlow.value = value
    }

    fun dropCollidedStart(control: LiveControl): Boolean = control.dropCollidedStart(wireFlow)

    fun announceBroadcast(
        control: LiveControl,
        origin: ExchangeBroadcastPublication,
        publication: ExchangeBroadcastPublication,
        currentBroadcast: () -> ExchangeBroadcastPublication?,
    ): Boolean = announceBroadcastOnControl(control, origin, publication, currentBroadcast, wireFlow)

    suspend fun resealBroadcast(
        control: LiveControl,
        entry: DeviceExchangeAccountEntry,
        publication: ExchangeBroadcastPublication?,
        source: SftpExchangeProducerSource,
        currentBroadcast: () -> ExchangeBroadcastPublication?,
    ) = resealBroadcastOnControl(control, entry, publication, source, currentBroadcast, wireFlow)

    suspend fun refreshShareRecord(
        control: LiveControl,
        entry: DeviceExchangeAccountEntry,
        target: ShareTarget,
        source: SftpExchangeProducerSource,
        sendGrants: suspend (LiveControl) -> Unit,
    ) = refreshShareRecordOnControl(control, entry, target, source, stateFlow, sendGrants)
}

internal fun classifyOpenFailure(
    failure: IOException?,
    sharing: Boolean,
    identity: String,
    hasBroadcast: Boolean,
    channels: TunnelFailureChannels,
): SessionOutcome {
    if (hasBroadcast && failure !is DeviceExchangeRefusedException) {
        channels.setWire(
            SftpServerTunnelManager.BroadcastWire.Failed(
                if (failure is DeviceExchangeNotEnrolledException) {
                    ExchangeMessage.ofWire(ExchangeMessage.REASON_NOT_ENROLLED)
                } else {
                    ExchangeLocalFailureClassifier.of(failure).message
                },
            ),
        )
    }
    return when (failure) {
        is DeviceExchangeNotEnrolledException -> {
            channels.setStreamHealth(identity to ExchangeStreamHealth.Refused(ExchangeMessage.REASON_NOT_ENROLLED))
            SessionOutcome(terminalState = SftpTunnelState.Off)
        }
        is DeviceExchangeRefusedException -> recordRefusal(failure.reason, identity, hasBroadcast, channels)
        is ExchangeCertificateUntrustedException, is ExchangeCertificateChangedException -> {
            Timber.w(failure, "SftpServerTunnelManager: exchange certificate refused")
            channels.setStreamHealth(identity to ExchangeStreamHealth.CertificateChanged)
            SessionOutcome(terminalState = SftpTunnelState.CertificateChanged)
        }
        else -> {
            logUnreachableFailure(failure)
            channels.setStreamHealth(
                identity to ExchangeStreamHealth.Unreachable(ExchangeLocalFailureClassifier.of(failure)),
            )
            if (sharing) channels.setState(SftpTunnelState.Unreachable)
            SessionOutcome()
        }
    }
}

internal fun recordRefusal(
    reason: String?,
    identity: String,
    hasBroadcast: Boolean,
    channels: TunnelFailureChannels,
): SessionOutcome {
    val refused = SftpTunnelState.Refused(reason ?: DeviceExchangeAccountClient.REASON_UNKNOWN)
    Timber.w("SftpServerTunnelManager: exchange server refused (%s)", refused.reason)
    if (hasBroadcast) {
        channels.setWire(SftpServerTunnelManager.BroadcastWire.Failed(ExchangeMessage.ofWire(refused.reason)))
    }
    channels.setState(refused)
    channels.setStreamHealth(identity to ExchangeStreamHealth.Refused(refused.reason))
    return SessionOutcome(terminalState = refused.takeIf { it.reason in TUNNEL_PERMANENT_REFUSALS })
}

internal fun launchInternetLossWatch(
    tunnels: CoroutineScope,
    ioDispatcher: CoroutineDispatcher,
    entry: DeviceExchangeAccountEntry,
    internetAvailable: StateFlow<Boolean>,
    closeConnection: () -> Unit,
): Job? = if (ExchangeCheckLadder.routeOf(entry.host) == ExchangeCheckRoute.INTERNET) {
    tunnels.launch(ioDispatcher) {
        internetAvailable.first { !it }
        Timber.i("SftpServerTunnelManager: internet lost on live stream, closing socket")
        closeConnection()
    }
} else {
    null
}

private fun logUnreachableFailure(failure: IOException?) {
    if (failure == null) {
        Timber.i("SftpServerTunnelManager: exchange server unreachable")
    } else if (failure.isExpectedOfflineIo()) {
        Timber.i(
            "SftpServerTunnelManager: exchange server unreachable (%s: %s)",
            failure.javaClass.simpleName,
            failure.message,
        )
    } else {
        Timber.i(failure, "SftpServerTunnelManager: exchange server unreachable")
    }
}

internal fun recordServeEnd(
    identity: String,
    pacerEnded: Boolean,
    stillActive: Boolean,
    hadPublishedShare: Boolean,
    channels: TunnelFailureChannels,
) {
    if (pacerEnded && stillActive) {
        channels.setStreamHealth(
            identity to ExchangeStreamHealth.Unreachable(ExchangeLocalFailure(ExchangeMessage.UNREACHABLE_SERVER)),
        )
    }
    if (hadPublishedShare && stillActive) {
        channels.setState(SftpTunnelState.Connecting)
    }
}

internal fun announceBroadcastOnControl(
    control: LiveControl,
    origin: ExchangeBroadcastPublication,
    publication: ExchangeBroadcastPublication,
    currentBroadcast: () -> ExchangeBroadcastPublication?,
    mutableWire: MutableStateFlow<SftpServerTunnelManager.BroadcastWire>,
): Boolean = synchronized(control) {
    val id = publication.record.broadcastId
    if (origin !== currentBroadcast()) {
        Timber.i("SftpServerTunnelManager: stale broadcast announce dropped (id=%s)", id.take(TUNNEL_LOGGED_ID_CHARS))
        false
    } else {
        writeBroadcastAnnouncement(control, id, publication, mutableWire)
    }
}

private fun writeBroadcastAnnouncement(
    control: LiveControl,
    id: String,
    publication: ExchangeBroadcastPublication,
    mutableWire: MutableStateFlow<SftpServerTunnelManager.BroadcastWire>,
): Boolean {
    val type = if (control.broadcastId == id) {
        DeviceExchangeEnvelope.TYPE_BROADCAST_UPDATE
    } else {
        DeviceExchangeEnvelope.TYPE_BROADCAST_START
    }
    val envelope = broadcastAnnounceEnvelope(type, publication)
    val previous = control.broadcastId
    control.broadcastId = id
    val starting = type == DeviceExchangeEnvelope.TYPE_BROADCAST_START
    if (starting) mutableWire.value = SftpServerTunnelManager.BroadcastWire.Sent(id)
    val sent = sendQuietly(control.session, envelope)
    if (sent) {
        Timber.i("SftpServerTunnelManager: broadcast announced %s", BroadcastAnnounceTrace.describe(type, publication))
    } else {
        control.broadcastId = previous
    }
    return sent && starting
}

internal suspend fun sealedBroadcastPublication(
    control: LiveControl,
    publication: ExchangeBroadcastPublication,
    source: SftpExchangeProducerSource,
): ExchangeBroadcastPublication {
    val devices = control.directory?.directory?.devices
    val entry = control.entry
    return if (devices == null || entry == null || !control.serverSeals) {
        publication
    } else {
        val sealed = source.sealedBroadcast(entry, publication.record, devices)
        control.broadcastKey = sealed.recipientsKey
        publication.copy(record = sealed.record)
    }
}

internal suspend fun resealBroadcastOnControl(
    control: LiveControl,
    entry: DeviceExchangeAccountEntry,
    publication: ExchangeBroadcastPublication?,
    source: SftpExchangeProducerSource,
    currentBroadcast: () -> ExchangeBroadcastPublication?,
    mutableWire: MutableStateFlow<SftpServerTunnelManager.BroadcastWire>,
) {
    val devices = control.directory?.directory?.devices
    if (publication != null && devices != null && control.serverSeals) {
        val sealed = source.sealedBroadcast(entry, publication.record, devices)
        if (sealed.recipientsKey != control.broadcastKey) {
            control.broadcastKey = sealed.recipientsKey
            announceBroadcastOnControl(
                control = control,
                origin = publication,
                publication = publication.copy(record = sealed.record),
                currentBroadcast = currentBroadcast,
                mutableWire = mutableWire,
            )
        }
    }
}

internal fun sendControlFarewell(
    left: Detached,
    offlineReason: String?,
    closeStream: (Closeable) -> Unit,
): Boolean {
    val control = left.control
    return try {
        val unpublished = if (offlineReason == null) unpublish(control) else true
        val ended = endAnnounced(control)
        val bye = if (offlineReason == null) {
            TUNNEL_BYE
        } else {
            DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_BYE) {
                addProperty(TUNNEL_KEY_OFFLINE_REASON, offlineReason)
            }
        }
        val sent = unpublished && ended && sendQuietly(control.session, bye)
        closeStream(control.session.connection)
        sent
    } finally {
        left.others.forEach(closeStream)
    }
}

internal fun keepaliveSecondsFor(publishing: Boolean): Int = if (publishing) {
    ExchangeKeepalivePacer.PROPOSED_SECONDS
} else {
    ExchangeKeepalivePacer.FOREGROUND_PROPOSED_SECONDS
}

internal data class TunnelStreamSpec(
    val client: DeviceExchangeAccountClient,
    val entry: DeviceExchangeAccountEntry,
    val tunnelId: String,
    val localPort: Int,
    val tls: SSLContext?,
    val ioDispatcher: CoroutineDispatcher,
    val track: (Closeable) -> Closeable,
    val close: (Closeable) -> Unit,
)

internal suspend fun runTunnelStream(spec: TunnelStreamSpec) {
    var data: ExchangeConnection? = null
    var secure: Socket? = null
    var local: Socket? = null
    try {
        val stream = spec.client.attach(spec.entry, spec.tunnelId).also { spec.track(it) }
        data = stream
        val clear: Socket = spec.tls?.let { context ->
            BroadcastTunnelTls.serve(context, stream.input, stream.output, stream).also {
                spec.track(it)
                secure = it
            }
        } ?: stream.socket
        val server = Socket(TUNNEL_LOOPBACK, spec.localPort).also { spec.track(it) }
        local = server
        coroutineScope {
            launch(spec.ioDispatcher) {
                pumpStream(clear.getInputStream(), server.getOutputStream(), clear, server, spec.close)
            }
            launch(spec.ioDispatcher) {
                pumpStream(server.getInputStream(), clear.getOutputStream(), clear, server, spec.close)
            }
        }
    } catch (e: IOException) {
        Timber.i(e, "SftpServerTunnelManager: tunnel could not be opened")
    } finally {
        secure?.let(spec.close)
        data?.let(spec.close)
        local?.let(spec.close)
    }
}

internal fun sendQuietly(control: DeviceExchangeSession, envelope: DeviceExchangeEnvelope): Boolean = try {
    control.send(envelope)
    true
} catch (e: IOException) {
    Timber.i(e, "SftpServerTunnelManager: %s write failed", envelope.type)
    false
}

internal fun endAnnounced(control: LiveControl): Boolean = synchronized(control) {
    val id = control.broadcastId
    if (id != null) {
        control.broadcastId = null
        sendQuietly(
            control.session,
            DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_BROADCAST_END) {
                addProperty(DeviceExchangeAccountClient.KEY_BROADCAST_ID, id)
            },
        )
    } else {
        true
    }
}

internal fun unpublish(control: LiveControl): Boolean = synchronized(control) {
    val id = control.resourceId
    if (id != null) {
        control.resourceId = null
        sendQuietly(
            control.session,
            DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_UNPUBLISH) {
                addProperty(DeviceExchangeAccountClient.KEY_RESOURCE_ID, id)
            },
        )
    } else {
        true
    }
}

internal fun publishEnvelope(record: SftpRendezvousResource) =
    DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_PUBLISH) {
        add(TUNNEL_KEY_RESOURCE, SftpRendezvousCodec.body(record))
    }

private fun pumpStream(
    from: InputStream,
    to: OutputStream,
    first: Closeable,
    second: Closeable,
    onClose: (Closeable) -> Unit,
) {
    val buffer = ByteArray(TUNNEL_BUFFER_SIZE)
    try {
        var read = from.read(buffer)
        while (read >= 0) {
            to.write(buffer, 0, read)
            to.flush()
            read = from.read(buffer)
        }
    } catch (e: IOException) {
        Timber.d(e, "SftpServerTunnelManager: tunnel stream closed")
    } finally {
        onClose(first)
        onClose(second)
    }
}

private fun broadcastAnnounceEnvelope(type: String, publication: ExchangeBroadcastPublication) =
    DeviceExchangeEnvelope.of(type) {
        add(TUNNEL_KEY_BROADCAST, SftpRendezvousCodec.body(publication.record))
        if (type == DeviceExchangeEnvelope.TYPE_BROADCAST_START) {
            addProperty(TUNNEL_KEY_MAX_LISTENERS, publication.maxListeners)
            if (publication.keyframeHint) {
                addProperty(DeviceExchangeEnvelope.KEY_KEYFRAME_HINT, true)
            }
        }
        add(TUNNEL_KEY_VERIFIERS, verifiersJson(publication))
    }

private fun verifiersJson(publication: ExchangeBroadcastPublication) = JsonArray().apply {
    publication.verifiers.forEach { verifier ->
        add(
            JsonObject().apply {
                addProperty("user", verifier.user)
                addProperty("salt", verifier.salt)
                addProperty("hash", verifier.hash)
            },
        )
    }
}

internal fun applyDirectoryUpdateToControl(
    control: LiveControl,
    entry: DeviceExchangeAccountEntry,
    envelope: DeviceExchangeEnvelope,
    isLive: Boolean,
    liveDirectory: MutableStateFlow<TunnelDirectory?>,
): Boolean {
    val held = control.directory
    val heldAudience = control.grantAudience
    if (envelope.type == DeviceExchangeEnvelope.TYPE_DIRECTORY) {
        control.directory = com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeDirectoryState.of(
            com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeDirectory.from(envelope),
        )
        control.grantAudience = com.sza.fastmediasorter.data.remote.exchange.ExchangeGrantAudiences.whole(
            envelope.members,
        )
    } else if (held != null) {
        when (
            val outcome = held.apply(
                com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeChanged.from(envelope),
            )
        ) {
            is DeviceExchangeDirectoryState.Outcome.Applied -> {
                control.directory = outcome.state
                control.grantAudience = com.sza.fastmediasorter.data.remote.exchange.ExchangeGrantAudiences.changed(
                    heldAudience,
                    envelope.members,
                )
            }
            DeviceExchangeDirectoryState.Outcome.Gap -> sendQuietly(control.session, TUNNEL_LIST)
            DeviceExchangeDirectoryState.Outcome.Stale -> Unit
        }
    }
    if (control.directory !== held && control.serverSeals && isLive) {
        liveDirectory.value = TunnelDirectory(entry.identity, control.directory?.directory)
    }
    return control.directory !== held || control.grantAudience !== heldAudience
}

internal suspend fun refreshShareRecordOnControl(
    control: LiveControl,
    entry: DeviceExchangeAccountEntry,
    target: ShareTarget,
    source: SftpExchangeProducerSource,
    mutableState: MutableStateFlow<SftpTunnelState>,
    sendGrants: suspend (LiveControl) -> Unit,
) {
    val producer = source.producer()?.takeIf { it.entry.deviceId == entry.deviceId }
    val freshRecord = producer?.let { source.shareRecord(it, target.localPort, target.hosts) }
    if (freshRecord == null) {
        if (control.resourceId != null) {
            unpublish(control)
            mutableState.value = SftpTunnelState.Off
        }
        control.record = null
        control.recipientsKey = null
        return
    }
    val previous = control.record
    val recordChanged = previous == null ||
        previous.name != freshRecord.name ||
        previous.resourceId != freshRecord.resourceId ||
        previous.shareId != freshRecord.shareId ||
        previous.descriptor != freshRecord.descriptor
    control.record = freshRecord
    if (control.resourceId == null) {
        control.resourceId = freshRecord.resourceId
        control.recipientsKey = null
        val devices = control.directory?.directory?.devices
        val initialSealed = source.sealedRecord(entry, freshRecord, control.serverSeals, devices)
        control.recipientsKey = initialSealed.recipientsKey
        sendQuietly(control.session, publishEnvelope(initialSealed.record))
        sendGrants(control)
    } else if (recordChanged) {
        control.recipientsKey = null
        if (!control.serverSeals || control.directory == null) {
            val initialSealed = source.sealedRecord(entry, freshRecord, control.serverSeals, null)
            control.recipientsKey = initialSealed.recipientsKey
            sendQuietly(control.session, publishEnvelope(initialSealed.record))
            sendGrants(control)
        }
    }
}

internal suspend fun resealRecordAndGrants(
    control: LiveControl,
    entry: DeviceExchangeAccountEntry,
    source: SftpExchangeProducerSource,
    sendGrants: suspend (LiveControl, Boolean) -> Unit,
) {
    val devices = control.directory?.directory?.devices
    val record = control.record
    if (devices != null && record != null) {
        val sealed = source.sealedRecord(entry, record, control.serverSeals, devices)
        if (sealed.recipientsKey != control.recipientsKey) {
            control.recipientsKey = sealed.recipientsKey
            if (control.resourceId != null) sendQuietly(control.session, publishEnvelope(sealed.record))
        }
    }
    val grantKey = control.grantAudience?.let(
        com.sza.fastmediasorter.data.remote.exchange.ExchangeGrantAudiences::keyOf,
    )
    if (grantKey != control.grantKey) {
        control.grantKey = grantKey
        sendGrants(control, control.resourceId != null)
    }
}
