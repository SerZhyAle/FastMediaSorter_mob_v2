package com.sza.fastmediasorter.domain.exchange

import com.sza.core.exchange.circle.CircleMode
import com.sza.fastmediasorter.core.di.ApplicationScope
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.data.remote.exchange.CircleMembershipManager
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeEnvelope
import com.sza.fastmediasorter.data.remote.exchange.ExchangeReceiverControlStreams
import com.sza.fastmediasorter.data.remote.exchange.ExchangeSealing
import com.sza.fastmediasorter.data.remote.sftp.anywhere.SftpServerTunnelManager
import com.sza.fastmediasorter.data.repository.ExchangeE2eRepository
import com.sza.fastmediasorter.domain.identity.GoogleIdentityRepository
import com.sza.fastmediasorter.domain.identity.PrimaryGoogleAccountState
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.ExchangeSealState
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.remotecontrol.RemoteControlRepository
import com.sza.fastmediasorter.domain.remotecontrol.RemoteTrustedController
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTransport
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import timber.log.Timber
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/** A `command-request` as read, with the receive-only entry it came on; null [origin] is the outgoing tunnel. */
private class IncomingCommand(val origin: DeviceExchangeAccountEntry?, val envelope: DeviceExchangeEnvelope)

/** A request whose box is already open, waiting for its turn. */
private class OpenedIncoming(val incoming: IncomingCommand, val command: RemoteOpenedCommand)

/**
 * The target half of REMOTE-CONTROL on the wire (DEVICE-EXCHANGE 1.18 item GC). Requests arrive on the outgoing
 * entry's tunnel and on every receive-only stream; each is copied at once into its own queue, so a consent prompt
 * holding one request for a minute never makes the two shared event flows drop a frame. The queue is worked in
 * arrival order and every answer goes back on the stream its request came on, only while that stream's `welcome`
 * lists `command` with `sealed`.
 */
/** Policy and directory dependencies bundled for [RemoteCommandCoordinator]. */
@Singleton
class RemoteCommandPolicyDeps @Inject constructor(
    val googleIdentity: GoogleIdentityRepository,
    val remoteControl: RemoteControlRepository,
    val circleMembership: CircleMembershipManager,
    val accountDirectories: AccountDirectoryShareManager,
)

@Singleton
class RemoteCommandCoordinator @Inject constructor(
    private val tunnel: SftpServerTunnelManager,
    private val receivers: ExchangeReceiverControlStreams,
    private val e2e: ExchangeE2eRepository,
    private val answers: RemoteCommandAnswerManager,
    private val policy: RemoteCommandPolicyDeps,
    @ApplicationScope private val scope: CoroutineScope,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {

    private val started = AtomicBoolean(false)
    private val queue = Channel<IncomingCommand>(QUEUE_CAPACITY)
    private val turns = Channel<OpenedIncoming>(QUEUE_CAPACITY)
    private val liveDevicesByIdentity = ConcurrentHashMap<String, List<SftpRendezvousDevice>>()

    /** Idempotent: a second call adds no second collector. */
    fun start() {
        if (!started.compareAndSet(false, true)) return
        scope.launch(ioDispatcher) {
            tunnel.controlEvents.collect { envelope -> enqueue(null, envelope) }
        }
        scope.launch(ioDispatcher) {
            receivers.events.collect { event -> enqueue(event.entry, event.envelope) }
        }
        scope.launch(ioDispatcher) {
            var wasSignedIn = false
            policy.googleIdentity.state.collect { identityState ->
                when (identityState) {
                    is PrimaryGoogleAccountState.Bound,
                    is PrimaryGoogleAccountState.NeedsResignIn,
                    -> wasSignedIn = true
                    is PrimaryGoogleAccountState.Unbound -> if (wasSignedIn) {
                        wasSignedIn = false
                        revokeDriveGrantsSafely()
                    }
                    else -> Unit
                }
            }
        }
        scope.launch(ioDispatcher) {
            tunnel.liveDirectory.collect { held ->
                if (held != null) {
                    val list = held.directory?.devices
                    if (list == null) {
                        liveDevicesByIdentity.remove(held.identity)
                    } else {
                        liveDevicesByIdentity[held.identity] = list
                    }
                }
                reconcileServerDirectorySafely(held?.identity, held?.directory?.devices)
            }
        }
        scope.launch(ioDispatcher) {
            for (incoming in queue) intake(incoming)
        }
        scope.launch(ioDispatcher) {
            for (opened in turns) serve(opened)
        }
    }

    private suspend fun reconcileServerDirectorySafely(
        identity: String?,
        devices: List<SftpRendezvousDevice>?,
    ) {
        val entry = if (identity != null && devices != null) {
            tunnel.liveEntry?.takeIf { it.identity == identity && it.acceptsCommands }
        } else {
            null
        }
        if (entry == null || devices == null) return
        try {
            reconcileForEntry(entry, devices)
        } catch (error: IOException) {
            Timber.w(error, "Could not reconcile server remote-control controllers")
        }
    }

    private suspend fun reconcileForEntry(
        entry: DeviceExchangeAccountEntry,
        devices: List<SftpRendezvousDevice>,
    ) {
        val sealing = e2e.sealing(entry, devices)
        // Keep grants_v3 and new-devices untouched while in personal mode (REMOTE-CONTROL 0.29 rule 35).
        if (policy.circleMembership.currentState(entry.deviceId).mode == CircleMode.PERSONAL) return
        val trusted = devices.mapNotNull { device ->
            val kem = device.e2eKem?.takeIf(String::isNotBlank)
            val eligible = kem != null &&
                device.deviceId != entry.deviceId &&
                device.canReceiveSealed &&
                sealing.states[device.deviceId] == ExchangeSealState.TRUSTED
            if (eligible) {
                RemoteTrustedController(device.deviceId, device.deviceName, requireNotNull(kem), RemoteTransport.SERVER)
            } else {
                null
            }
        }
        val changed = sealing.states.filterValues { it == ExchangeSealState.KEY_CHANGED }.keys
        policy.remoteControl.reconcileControllers(RemoteTransport.SERVER, trusted, changed, complete = true)
    }

    private suspend fun revokeDriveGrantsSafely() {
        try {
            policy.remoteControl.revokeCarrier(RemoteTransport.VIA_GD)
        } catch (error: IOException) {
            Timber.w(error, "Could not revoke Google Drive remote-control grants on sign-out")
        }
    }

    private fun enqueue(origin: DeviceExchangeAccountEntry?, envelope: DeviceExchangeEnvelope) {
        if (envelope.type != DeviceExchangeEnvelope.TYPE_COMMAND_REQUEST) return
        // A full queue drops the newest: the controller's own time-out answers it, as for a box that does not open.
        if (queue.trySend(IncomingCommand(origin, envelope)).isFailure) {
            Timber.w("RemoteCommandCoordinator: request queue full, a command-request was dropped")
        }
    }

    // Boxes are opened on arrival, so a withdrawal is not held behind a consent prompt (REMOTE-CONTROL rule 12).
    private suspend fun intake(incoming: IncomingCommand) {
        val entry = incoming.origin ?: tunnel.liveEntry
        if (entry == null || !entry.mayProduce) {
            Timber.i("RemoteCommandCoordinator: command-request with no member entry to open it")
            return
        }
        val command = answers.open(incoming.envelope, RemoteTransport.SERVER) { sealingFor(entry) } ?: return
        val opened = OpenedIncoming(incoming, command)
        if (command.outOfBand) {
            scope.launch(ioDispatcher) { serve(opened) }
        } else if (turns.trySend(opened).isFailure) {
            Timber.w("RemoteCommandCoordinator: turn queue full, a command-request was dropped")
        }
    }

    private suspend fun serve(opened: OpenedIncoming) {
        when (val turn = answers.take(opened.command)) {
            is RemoteCommandTurn.Ready -> deliver(opened.incoming, turn.reply)
            // A question waiting for the person must not stall the requests behind it.
            is RemoteCommandTurn.Waiting -> scope.launch(ioDispatcher) { deliver(opened.incoming, turn.reply()) }
        }
    }

    private suspend fun deliver(incoming: IncomingCommand, reply: RemoteCommandReply) {
        val carries = incoming.origin?.let { receivers.carriesCommands(it.identity) } ?: tunnel.liveCarriesCommands
        val sent = carries && if (incoming.origin != null) {
            receivers.send(incoming.origin.identity, reply.envelope)
        } else {
            tunnel.sendControl(reply.envelope)
        }
        if (!sent) Timber.i("RemoteCommandCoordinator: command-result not sent, no command stream")
        reply.afterAnswer?.invoke()
    }

    private suspend fun sealingFor(entry: DeviceExchangeAccountEntry): ExchangeSealing {
        val base = e2e.trustedSealing(entry)
        val circleState = policy.circleMembership.currentState(entry.deviceId)
        if (circleState.mode != CircleMode.PERSONAL) return base
        val devices = liveDevicesByIdentity[entry.identity] ?: policy.accountDirectories.directories.replayCache
            .lastOrNull()
            ?.filterIsInstance<SharedAccountDirectory.Listed>()
            ?.firstOrNull { it.entry.identity == entry.identity }
            ?.devices
        return enrichCircleSealing(
            base = base,
            circleState = circleState,
            devices = devices,
            scope = policy.circleMembership.serverScope(entry),
            isVerifiedMember = policy.circleMembership::isVerifiedMember,
        )
    }

    private companion object {
        const val QUEUE_CAPACITY = 64
    }
}
