package com.sza.fastmediasorter.data.remote.sftp.anywhere

import com.sza.fastmediasorter.data.broadcast.exchange.ExchangeBroadcastGrants
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeAccountClient
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeEnvelope
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeSession
import com.sza.fastmediasorter.data.remote.exchange.ExchangeBroadcastPublication
import com.sza.fastmediasorter.data.remote.exchange.ExchangeControlRequestGate
import com.sza.fastmediasorter.data.remote.exchange.ExchangeKeepalivePacer
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.ExchangeStreamHealth
import com.sza.fastmediasorter.domain.model.SftpRendezvousResource
import com.sza.fastmediasorter.domain.model.SftpTunnelState
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference

/** Shared dependencies for control-stream session helpers extracted from [SftpServerTunnelManager]. */
internal class TunnelSessionDeps(
    val client: DeviceExchangeAccountClient,
    val source: SftpExchangeProducerSource,
    val broadcastGrants: ExchangeBroadcastGrants,
    val ioDispatcher: CoroutineDispatcher,
    val internetAvailable: StateFlow<Boolean>,
    val resealTriggers: Flow<Unit>,
)

/** Mutable state channels updated during a live control-stream session. */
internal class TunnelSessionState(
    val live: AtomicReference<LiveControl?>,
    val channels: TunnelFailureChannels,
    private val grantedFlow: MutableStateFlow<Set<String>>,
    private val liveDirectoryFlow: MutableStateFlow<TunnelDirectory?>,
    private val controlEventsFlow: MutableSharedFlow<DeviceExchangeEnvelope>,
) {
    fun clearGranted() {
        grantedFlow.value = emptySet()
    }

    fun addGranted(id: String) {
        grantedFlow.value = grantedFlow.value + id
    }

    fun setLiveDirectory(value: TunnelDirectory?) {
        liveDirectoryFlow.value = value
    }

    fun emitControlEvent(envelope: DeviceExchangeEnvelope) {
        controlEventsFlow.tryEmit(envelope)
    }

    fun applyDirectoryUpdate(
        control: LiveControl,
        entry: DeviceExchangeAccountEntry,
        envelope: DeviceExchangeEnvelope,
    ): Boolean = applyDirectoryUpdateToControl(
        control,
        entry,
        envelope,
        live.get() === control,
        liveDirectoryFlow,
    )
}

/** Callbacks back into [SftpServerTunnelManager] for volatile targets and tracked sockets. */
internal class TunnelSessionAccess(
    val share: () -> ShareTarget?,
    val broadcast: () -> ExchangeBroadcastPublication?,
    val track: (Closeable) -> Closeable,
    val close: (Closeable) -> Unit,
)

/** Bundled context keeping session helper signatures compact for detekt. */
internal class TunnelSessionContext(
    val deps: TunnelSessionDeps,
    val state: TunnelSessionState,
    val access: TunnelSessionAccess,
)

// The server keeps a grant's `access` in memory only while this device is online, as it keeps `access` (7.9).
// Item BD: a broadcast's guest grants live with the broadcast, so they go only while it is the announced one.
// Item DJ: a pass that read the audience before a grant was listed sends its registering box; serialising the
// passes keeps that box from landing after the real one a later pass sent, which would replace it at the server.
internal suspend fun sendGrantsOnControl(
    control: LiveControl,
    folders: Boolean,
    source: SftpExchangeProducerSource,
    share: ShareTarget?,
    broadcast: ExchangeBroadcastPublication?,
) = control.grantLock.withLock {
    val entry = control.entry ?: return@withLock
    val sealing = ExchangeGrantSealing(entry, control.serverSeals, control.grantAudience)
    val target = share?.takeIf { folders }
    target?.let { source.grantEnvelopes(it.localPort, it.hosts, sealing) }.orEmpty()
        .forEach { sendGrantOnControl(control, it) }
    if (control.announces(broadcast)) {
        source.broadcastGrantEnvelopes(sealing).forEach { sendGrantOnControl(control, it) }
    }
}

private fun sendGrantOnControl(control: LiveControl, envelope: DeviceExchangeEnvelope) {
    if (!sendQuietly(control.session, envelope)) return
    envelope.string(DeviceExchangeEnvelope.KEY_GRANT_ID)?.let { grantId ->
        control.grantSent(grantId, envelope.string(DeviceExchangeAccountClient.KEY_BROADCAST_ID) != null)
    }
}

internal suspend fun serveControlSession(
    tunnels: CoroutineScope,
    control: LiveControl,
    entry: DeviceExchangeAccountEntry,
    record: SftpRendezvousResource?,
    sharePort: Int?,
    ctx: TunnelSessionContext,
): SessionOutcome {
    val session = control.session
    val intervalMs = (session.welcome.keepaliveSeconds ?: keepaliveSecondsFor(record != null)).toLong() *
        TUNNEL_MILLIS_PER_SECOND
    val pacer = ExchangeKeepalivePacer(intervalMs)
    val keepalive = tunnels.launch(ctx.deps.ioDispatcher) { keepaliveControl(session, pacer, ctx.access.close) }
    val offlineWatch = launchInternetLossWatch(
        tunnels,
        ctx.deps.ioDispatcher,
        entry,
        ctx.deps.internetAvailable,
    ) {
        ctx.access.close(session.connection)
    }
    val resealWatch = tunnels.launch(ctx.deps.ioDispatcher) {
        ctx.deps.resealTriggers.collect {
            control.directoryLock.withLock { refreshAndResealControl(control, entry, ctx) }
        }
    }
    var outcome = SessionOutcome(wasWelcomed = true)
    var end: ControlStreamEnd? = null
    try {
        bootstrapServedSession(control, entry, record, ctx)
        outcome = readControlFrames(tunnels, control, entry, sharePort, pacer, ctx)
        if (outcome == SessionOutcome(wasWelcomed = true)) {
            end = ControlStreamEnd.SERVER_CLOSED
            end.report(null, pacer.sessionAgeMs(), pacer.silentForMs())
        }
    } catch (e: IOException) {
        end = ControlStreamEnd.of(e, pacer.ended, detached = !currentCoroutineContext().isActive)
        end.report(e, pacer.sessionAgeMs(), pacer.silentForMs())
    } finally {
        resealWatch.cancel()
        offlineWatch?.cancel()
        keepalive.cancel()
    }
    if (end != null) {
        recordServeEnd(
            identity = entry.identity,
            pacerEnded = pacer.ended,
            stillActive = currentCoroutineContext().isActive,
            hadPublishedShare = record != null && ctx.access.share() != null,
            channels = ctx.state.channels,
        )
    }
    return outcome.copy(stableSession = pacer.isStableSession(session.welcome.keepaliveSeconds))
}

private suspend fun bootstrapServedSession(
    control: LiveControl,
    entry: DeviceExchangeAccountEntry,
    record: SftpRendezvousResource?,
    ctx: TunnelSessionContext,
): Boolean {
    val session = control.session
    val source = ctx.deps.source
    source.rememberWelcome(entry, session.welcome)
    control.serverSeals = DeviceExchangeAccountEntry.FEATURE_SEALED in session.welcome.features
    control.serverCommands = DeviceExchangeAccountEntry.carriesCommands(session.welcome.features)
    control.serverSchedule = DeviceExchangeAccountEntry.carriesSchedule(session.welcome.features)
    // Pick up a share started while openAuthenticated was in flight without reconnecting.
    val effectiveRecord = record ?: ctx.access.share()?.let { target ->
        source.producer()
            ?.takeIf { it.entry.identity == entry.identity }
            ?.let { source.shareRecord(it, target.localPort, target.hosts) }
    }
    control.record = effectiveRecord
    control.entry = entry
    ctx.state.clearGranted()
    effectiveRecord?.let {
        session.send(publishEnvelope(source.sealedRecord(entry, it, control.serverSeals, null).record))
        control.resourceId = it.resourceId
        sendGrantsOnControl(control, true, source, ctx.access.share(), ctx.access.broadcast())
    }
    ctx.state.live.set(control)
    ctx.state.channels.setStreamHealth(entry.identity to ExchangeStreamHealth.Connected)
    if (control.serverSeals) {
        ctx.state.setLiveDirectory(TunnelDirectory(entry.identity, null))
        sendQuietly(session, TUNNEL_LIST)
        sendQuietly(session, TUNNEL_SUBSCRIBE)
    }
    val started = ctx.access.broadcast()?.let {
        val sealed = sealedBroadcastPublication(control, it, source)
        ctx.state.channels.announceBroadcast(control, it, sealed, ctx.access.broadcast)
    } == true
    if (started) sendGrantsOnControl(control, false, source, ctx.access.share(), ctx.access.broadcast())
    if (effectiveRecord == null && !control.serverSeals && !started) sendQuietly(session, TUNNEL_KEEPALIVE)
    ctx.state.emitControlEvent(DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_WELCOME))
    return started
}

private suspend fun readControlFrames(
    tunnels: CoroutineScope,
    control: LiveControl,
    entry: DeviceExchangeAccountEntry,
    sharePort: Int?,
    pacer: ExchangeKeepalivePacer,
    ctx: TunnelSessionContext,
): SessionOutcome {
    var envelope = control.session.receive()
    var refused: SessionOutcome? = null
    while (envelope != null && refused == null) {
        pacer.heard()
        refused = handleControlEnvelope(tunnels, control, envelope, entry, sharePort, ctx)
        envelope = if (refused == null) control.session.receive() else null
    }
    return refused?.copy(wasWelcomed = true) ?: SessionOutcome(wasWelcomed = true)
}

/** Acts on one control-stream envelope; a non-null outcome ends the session. */
private fun handleControlEnvelope(
    tunnels: CoroutineScope,
    control: LiveControl,
    envelope: DeviceExchangeEnvelope,
    entry: DeviceExchangeAccountEntry,
    sharePort: Int?,
    ctx: TunnelSessionContext,
): SessionOutcome? = when (envelope.type) {
    DeviceExchangeEnvelope.TYPE_PUBLISHED -> {
        ctx.state.channels.setState(
            SftpTunnelState.Registered(envelope.int(TUNNEL_KEY_PUBLIC_PORT)?.takeIf { it > 0 }),
        )
        null
    }
    DeviceExchangeEnvelope.TYPE_SESSION_REPLACED -> {
        Timber.i("SftpServerTunnelManager: session replaced by another copy")
        ctx.state.channels.setStreamHealth(entry.identity to ExchangeStreamHealth.SessionReplaced)
        SessionOutcome(wasWelcomed = true, sessionReplaced = true)
    }
    DeviceExchangeEnvelope.TYPE_REFUSED -> refusedOnControl(control, envelope, entry.identity, ctx)
    else -> {
        handleControlNotification(tunnels, control, envelope, entry, sharePort, ctx)
        null
    }
}

private fun handleControlNotification(
    tunnels: CoroutineScope,
    control: LiveControl,
    envelope: DeviceExchangeEnvelope,
    entry: DeviceExchangeAccountEntry,
    sharePort: Int?,
    ctx: TunnelSessionContext,
) {
    val activeBroadcast = ctx.access.broadcast()
    when (envelope.type) {
        DeviceExchangeEnvelope.TYPE_BROADCAST_STARTED ->
            envelope.string(DeviceExchangeAccountClient.KEY_BROADCAST_ID)?.takeIf { it == control.broadcastId }
                ?.let { ctx.state.channels.setWire(SftpServerTunnelManager.BroadcastWire.Started(it)) }
        DeviceExchangeEnvelope.TYPE_BROADCAST_KEYFRAME_HINT ->
            envelope.string(DeviceExchangeAccountClient.KEY_BROADCAST_ID)
                ?.takeIf { it == control.broadcastId && activeBroadcast?.record?.broadcastId == it }
                ?.let(ctx.deps.source::onBroadcastKeyframeHint)
        DeviceExchangeEnvelope.TYPE_GRANTED -> envelope.string(DeviceExchangeEnvelope.KEY_GRANT_ID)?.let { id ->
            control.grantAnswered(id)
            ctx.state.addGranted(id)
            ctx.deps.broadcastGrants.markGranted(id)
        }
        DeviceExchangeEnvelope.TYPE_CHANGED -> followDirectoryUpdate(tunnels, control, entry, envelope, ctx)
        in TUNNEL_FORWARDED_TYPES -> {
            ctx.state.emitControlEvent(envelope)
            if (envelope.type == DeviceExchangeEnvelope.TYPE_DIRECTORY) {
                control.requestGate.onEnvelope(envelope)
                followDirectoryUpdate(tunnels, control, entry, envelope, ctx)
            }
        }
        DeviceExchangeEnvelope.TYPE_OPEN -> handleOpenTunnel(tunnels, entry, envelope, sharePort, ctx)
        else -> control.requestGate.onEnvelope(envelope)
    }
}

private fun handleOpenTunnel(
    tunnels: CoroutineScope,
    entry: DeviceExchangeAccountEntry,
    envelope: DeviceExchangeEnvelope,
    sharePort: Int?,
    ctx: TunnelSessionContext,
) {
    val id = envelope.string(DeviceExchangeAccountClient.KEY_TUNNEL_ID) ?: return
    val effectiveSharePort = ctx.access.share()?.localPort ?: sharePort
    val port = tunnelPort(envelope, effectiveSharePort, ctx.access.broadcast())
    val broadcastId = envelope.string(DeviceExchangeAccountClient.KEY_BROADCAST_ID)
    val tls = broadcastId?.let(ctx.deps.source::tunnelTls)
    when {
        port == null -> Timber.i("SftpServerTunnelManager: open for nothing this device serves now")
        broadcastId != null && tls == null ->
            Timber.i("SftpServerTunnelManager: broadcast open refused, no tunnel identity")
        else -> tunnels.launch(ctx.deps.ioDispatcher) {
            runTunnelStream(
                TunnelStreamSpec(
                    client = ctx.deps.client,
                    entry = entry,
                    tunnelId = id,
                    localPort = port,
                    tls = tls,
                    ioDispatcher = ctx.deps.ioDispatcher,
                    track = ctx.access.track,
                    close = ctx.access.close,
                ),
            )
        }
    }
}

// Item BD: a grant's refusal carries no grantId, so a grant reason while a sent grant is unanswered belongs to
// the oldest one; ending the session for it would reconnect and be refused again in a loop.
private fun refusedOnControl(
    control: LiveControl,
    envelope: DeviceExchangeEnvelope,
    identity: String,
    ctx: TunnelSessionContext,
): SessionOutcome? {
    val reason = envelope.string(DeviceExchangeEnvelope.KEY_REASON)
    if (reason in ExchangeControlRequestGate.SESSION_FATAL_REFUSALS) {
        return recordRefusal(reason, identity, ctx.access.broadcast() != null, ctx.state.channels)
    }
    // The stream stays up and the announcer starts again under a new id; enroll and publish keep the
    // permanent handling of PERMANENT_REFUSALS.
    val collided = reason == DeviceExchangeEnvelope.REASON_ID_COLLISION &&
        ctx.state.channels.dropCollidedStart(control)
    val grant = control.takeIf { !collided && reason in TUNNEL_GRANT_REFUSALS }?.oldestUnanswered()
    return when {
        collided -> null.also { Timber.w("SftpServerTunnelManager: broadcast id held by another device") }
        grant != null -> null.also {
            if (grant.broadcast) ctx.deps.broadcastGrants.markRefusedPending()
            Timber.w("SftpServerTunnelManager: grant refused (%s)", reason)
        }
        control.requestGate.onEnvelope(envelope) -> null
        else -> recordRefusal(reason, identity, ctx.access.broadcast() != null, ctx.state.channels)
    }
}

// A directory replaces the held list; a changed is applied in revision order, and a skipped revision asks
// for the whole list again, as every subscribed client does (7.4).
// Applied on the reading thread, so pushes keep their order; only the sealing and the write are launched.
private fun followDirectoryUpdate(
    tunnels: CoroutineScope,
    control: LiveControl,
    entry: DeviceExchangeAccountEntry,
    envelope: DeviceExchangeEnvelope,
    ctx: TunnelSessionContext,
) {
    val changed = ctx.state.applyDirectoryUpdate(control, entry, envelope)
    if (changed) {
        tunnels.launch(ctx.deps.ioDispatcher) { control.directoryLock.withLock { resealControl(control, entry, ctx) } }
    }
}

internal suspend fun refreshAndResealControl(
    control: LiveControl,
    entry: DeviceExchangeAccountEntry,
    ctx: TunnelSessionContext,
) {
    ctx.access.share()?.let { target ->
        ctx.state.channels.refreshShareRecord(control, entry, target, ctx.deps.source) { c ->
            sendGrantsOnControl(c, true, ctx.deps.source, ctx.access.share(), ctx.access.broadcast())
        }
    }
    resealControl(control, entry, ctx)
}

private suspend fun resealControl(
    control: LiveControl,
    entry: DeviceExchangeAccountEntry,
    ctx: TunnelSessionContext,
) {
    ctx.state.channels.resealBroadcast(
        control,
        entry,
        ctx.access.broadcast(),
        ctx.deps.source,
        ctx.access.broadcast,
    )
    resealRecordAndGrants(control, entry, ctx.deps.source) { c, folders ->
        sendGrantsOnControl(c, folders, ctx.deps.source, ctx.access.share(), ctx.access.broadcast())
    }
}

// An open names a broadcast by its id and scheme (7.5); without one it is for the share.
private fun tunnelPort(
    open: DeviceExchangeEnvelope,
    sharePort: Int?,
    broadcast: ExchangeBroadcastPublication?,
): Int? {
    val broadcastId = open.string(DeviceExchangeAccountClient.KEY_BROADCAST_ID) ?: return sharePort
    val scheme = open.string(DeviceExchangeAccountClient.KEY_SCHEME)
    return broadcast?.takeIf { it.record.broadcastId == broadcastId }?.localPorts?.get(scheme)
}

// Paced in real time (ExchangeKeepalivePacer): a dead stream is found by the server's window, which TCP alone
// could take many minutes to notice (contract section 7.3).
private suspend fun keepaliveControl(
    control: DeviceExchangeSession,
    pacer: ExchangeKeepalivePacer,
    close: (Closeable) -> Unit,
) {
    pacer.pace { sendQuietly(control, TUNNEL_KEEPALIVE) }
    Timber.i("SftpServerTunnelManager: keepalive window missed or write failed")
    close(control.connection)
}
