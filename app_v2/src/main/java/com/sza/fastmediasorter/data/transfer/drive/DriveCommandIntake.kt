package com.sza.fastmediasorter.data.transfer.drive

import com.google.gson.JsonParser
import com.sza.core.exchange.circle.CircleCrypto
import com.sza.core.exchange.circle.CircleMode
import com.sza.fastmediasorter.core.di.ApplicationScope
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.remote.exchange.CircleMembershipManager
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeE2eKeyStore
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeEnvelope
import com.sza.fastmediasorter.data.remote.exchange.ExchangeSealing
import com.sza.fastmediasorter.data.remotecontrol.DriveCommandTrustState
import com.sza.fastmediasorter.data.remotecontrol.DriveCommandTrustStore
import com.sza.fastmediasorter.data.security.e2e.E2eSelf
import com.sza.fastmediasorter.domain.exchange.RemoteCommandAnswerManager
import com.sza.fastmediasorter.domain.exchange.RemoteCommandReply
import com.sza.fastmediasorter.domain.exchange.RemoteCommandTurn
import com.sza.fastmediasorter.domain.exchange.enrichCircleSealing
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.model.transfer.CrossDevicePacketEntry
import com.sza.fastmediasorter.domain.model.transfer.CrossDevicePacketExpiry
import com.sza.fastmediasorter.domain.model.transfer.CrossDevicePacketManifest
import com.sza.fastmediasorter.domain.model.transfer.CrossDevicePayloadKind
import com.sza.fastmediasorter.domain.model.transfer.DriveCommandPackets
import com.sza.fastmediasorter.domain.model.transfer.DriveCommandParty
import com.sza.fastmediasorter.domain.port.LocalDeviceIdentity
import com.sza.fastmediasorter.domain.remotecontrol.RemoteControlRepository
import com.sza.fastmediasorter.domain.remotecontrol.RemoteTrustedController
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTransport
import com.sza.fastmediasorter.domain.transfer.CrossDeviceTransferRepository
import com.sza.fastmediasorter.domain.transfer.OwnDriveDevices
import com.sza.fastmediasorter.domain.usecase.transfer.ReceiveCrossDevicePacketUseCase
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import timber.log.Timber
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.inject.Inject

/**
 * S5240: the target half of the Drive command carrier (contract DEVICE-EXCHANGE 1.30 items HH and HJ).
 * A `COMMAND_REQUEST` addressed to this device is opened as an item DH box and judged by the same
 * rules 8 to 12 that decide a server request, because the transport never widens a right
 * (REMOTE-CONTROL rule 23, ADR-1); the controller is the `from` of the opened box, never the manifest.
 */
class DriveCommandIntake @Inject constructor(
    private val repository: CrossDeviceTransferRepository,
    private val answers: RemoteCommandAnswerManager,
    private val trustStore: DriveCommandTrustStore,
    private val keyStore: DeviceExchangeE2eKeyStore,
    private val driveDevices: OwnDriveDevices,
    private val remoteControl: RemoteControlRepository,
    private val circleMembership: CircleMembershipManager,
    @ApplicationScope private val scope: CoroutineScope,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {

    // A request is handled once: an answered one is deleted, a sealed-failed one waits for its expiry.
    private val handled = ConcurrentHashMap<String, Long>()

    /** Answer [entry] when it is a `COMMAND_REQUEST` targeted at [self]; anything else is ignored. */
    suspend fun handle(entry: CrossDevicePacketEntry, self: LocalDeviceIdentity, serverNowMs: Long) {
        handled.entries.removeIf { serverNowMs - it.value > HANDLED_MEMORY_MS }
        val manifest = entry.manifest
        val isOurs = manifest.payloadKind == CrossDevicePayloadKind.COMMAND_REQUEST &&
            ReceiveCrossDevicePacketUseCase.isTargetedAt(manifest, self)
        if (!isOurs || handled.putIfAbsent(entry.packetId, serverNowMs) != null) return
        runCatching { answer(entry, manifest, self) }
            .onFailure { error ->
                error.rethrowIfCancellation()
                // Not answered: forget it so a later poll tries again within the request's lifetime.
                handled.remove(entry.packetId)
                Timber.w(error, "Drive command %s not answered", entry.packetId)
            }
    }

    private suspend fun answer(
        entry: CrossDevicePacketEntry,
        manifest: CrossDevicePacketManifest,
        self: LocalDeviceIdentity
    ) {
        val records = reconcileDriveControllersSafely(self)
        val command = answers.open(requestEnvelope(manifest), RemoteTransport.VIA_GD) { driveSealing(self, records) }
            // sealed-failed is logged inside; the packet is never deleted by the target (item HH).
            ?: return
        when (val turn = answers.take(command)) {
            is RemoteCommandTurn.Ready -> deliver(entry, self, turn.reply)
            // REMOTE-CONTROL rule 12: the poll goes on while a question waits for the person.
            is RemoteCommandTurn.Waiting -> scope.launch(ioDispatcher) { deliverLater(entry, self, turn) }
        }
    }

    private suspend fun reconcileDriveControllersSafely(self: LocalDeviceIdentity): List<SftpRendezvousDevice>? {
        val records = driveDevices.records()
            .onFailure { Timber.d(it, "Drive device records not read for remote-control reconciliation") }
            .getOrNull() ?: return null
        try {
            val circlePersonal = circleMembership.currentState(self.deviceId).mode == CircleMode.PERSONAL
            val trusted = mutableListOf<RemoteTrustedController>()
            val changed = LinkedHashSet<String>()
            records
                .filter { it.deviceId != self.deviceId && it.canReceiveSealed }
                .forEach { device ->
                    val kem = device.e2eKem?.takeIf(String::isNotBlank) ?: return@forEach
                    when (trustStore.state(self.deviceId, device.deviceId, kem)) {
                        DriveCommandTrustState.TRUSTED -> trusted += RemoteTrustedController(
                            device.deviceId,
                            device.deviceName,
                            kem,
                            RemoteTransport.VIA_GD,
                        )
                        DriveCommandTrustState.KEY_CHANGED -> changed += device.deviceId
                        DriveCommandTrustState.E2E_MISSING -> Unit
                    }
                }
            // Keep grants_v3 and new-devices untouched while in personal mode (REMOTE-CONTROL 0.29 rule 35).
            if (!circlePersonal) {
                remoteControl.reconcileControllers(RemoteTransport.VIA_GD, trusted, changed, complete = true)
            }
        } catch (error: IOException) {
            Timber.w(error, "Could not reconcile Google Drive remote-control controllers")
        }
        return records
    }

    private suspend fun deliverLater(
        entry: CrossDevicePacketEntry,
        self: LocalDeviceIdentity,
        turn: RemoteCommandTurn.Waiting,
    ) {
        runCatching { deliver(entry, self, turn.reply()) }
            .onFailure { error ->
                error.rethrowIfCancellation()
                handled.remove(entry.packetId)
                Timber.w(error, "Drive command %s not answered after its wait", entry.packetId)
            }
    }

    private suspend fun deliver(entry: CrossDevicePacketEntry, self: LocalDeviceIdentity, reply: RemoteCommandReply) {
        val controller = reply.envelope.string(RemoteCommandAnswerManager.KEY_TO_DEVICE_ID)
        val published = controller != null && publish(entry, self, controller, reply)
        if (published) reply.afterAnswer?.invoke()
        if (published || reply.refused) {
            // The answer written or the refusal logged both count: the packet has nothing further to give (item HJ).
            repository.deletePacket(entry).getOrThrow()
        } else {
            // The answer never left: forget it so a later poll replays the ring's stored answer within the lifetime.
            handled.remove(entry.packetId)
        }
    }

    private fun requestEnvelope(manifest: CrossDevicePacketManifest): DeviceExchangeEnvelope =
        DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_COMMAND_REQUEST) {
            addProperty(RemoteCommandAnswerManager.KEY_REQUEST_ID, manifest.packetId)
            manifest.command?.let { add(RemoteCommandAnswerManager.KEY_BOX, JsonParser.parseString(it)) }
        }

    private suspend fun publish(
        entry: CrossDevicePacketEntry,
        self: LocalDeviceIdentity,
        controllerId: String,
        reply: RemoteCommandReply
    ): Boolean {
        val box = reply.envelope.obj(RemoteCommandAnswerManager.KEY_BOX) ?: return false
        return repository.publishPacket(
            DriveCommandPackets.result(
                packetId = freshPacketId(),
                createdAtEpochMs = System.currentTimeMillis(),
                sender = DriveCommandParty(self.deviceId, self.displayName),
                controller = DriveCommandParty(controllerId, entry.manifest.senderDeviceName),
                inReplyTo = entry.packetId,
                result = box.toString()
            ),
            emptyList()
        ).isSuccess
    }

    // The Drive record's key stands where the server's directory stands: same trust, same opening check (item HI).
    private suspend fun driveSealing(
        self: LocalDeviceIdentity,
        records: List<SftpRendezvousDevice>?,
    ): ExchangeSealing {
        val base = ExchangeSealing(
            self = keyStore.keyFor(self.deviceId)?.let { key -> E2eSelf(self.deviceId, key) },
            recipients = emptyList(),
            states = emptyMap(),
            trusted = trustStore.trusted(self.deviceId),
        )
        val circleState = circleMembership.currentState(self.deviceId)
        return enrichCircleSealing(
            base = base,
            circleState = circleState,
            devices = records,
            scope = CircleCrypto.driveScope(),
            isVerifiedMember = circleMembership::isVerifiedMember,
        )
    }

    private fun freshPacketId(): String = UUID.randomUUID().toString().replace("-", "")

    private companion object {
        val HANDLED_MEMORY_MS: Long = TimeUnit.SECONDS.toMillis(CrossDevicePacketExpiry.COMMAND_REQUEST_TTL_SECONDS)
    }
}
