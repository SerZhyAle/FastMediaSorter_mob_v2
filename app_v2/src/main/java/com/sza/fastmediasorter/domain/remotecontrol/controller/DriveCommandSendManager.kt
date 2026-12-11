package com.sza.fastmediasorter.domain.remotecontrol.controller

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeE2eKeyStore
import com.sza.fastmediasorter.data.remote.exchange.ExchangeSealing
import com.sza.fastmediasorter.data.remotecontrol.DriveCommandTrustState
import com.sza.fastmediasorter.data.remotecontrol.DriveCommandTrustStore
import com.sza.fastmediasorter.data.security.e2e.E2eDeviceKey
import com.sza.fastmediasorter.data.security.e2e.E2eOpenResult
import com.sza.fastmediasorter.data.security.e2e.E2eRandom
import com.sza.fastmediasorter.data.security.e2e.E2eRecipient
import com.sza.fastmediasorter.data.security.e2e.E2eSealedBox
import com.sza.fastmediasorter.data.security.e2e.E2eSelf
import com.sza.fastmediasorter.domain.model.ExchangeSealState
import com.sza.fastmediasorter.domain.model.transfer.CrossDevicePacketExpiry
import com.sza.fastmediasorter.domain.model.transfer.CrossDevicePayloadKind
import com.sza.fastmediasorter.domain.model.transfer.CrossDeviceQueueSnapshot
import com.sza.fastmediasorter.domain.model.transfer.DriveCommandPackets
import com.sza.fastmediasorter.domain.model.transfer.DriveCommandParty
import com.sza.fastmediasorter.domain.model.transfer.DrivePacketNames
import com.sza.fastmediasorter.domain.port.LocalDeviceIdentity
import com.sza.fastmediasorter.domain.port.LocalDeviceIdentitySource
import com.sza.fastmediasorter.domain.transfer.CrossDeviceTransferRepository
import com.sza.fastmediasorter.domain.transfer.DriveQueueSnapshots
import com.sza.fastmediasorter.domain.transfer.PollDemand
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/** One command ready to leave over Drive: to [targetDeviceId], whose record key is [targetKem]. */
class DriveCommandOutbound(
    val targetDeviceId: String,
    val targetDeviceName: String,
    val targetKem: String?,
    val requestId: String,
    val payload: JsonObject,
    val extraWaitSeconds: Long = 0L,
)

/**
 * S5240: the controller half of the Drive command carrier (contract DEVICE-EXCHANGE 1.30 items HH and
 * HJ, REMOTE-CONTROL rule 24). Seals the request to the one target, publishes the packet manifest-last,
 * and watches the queue for the sealed answer. The wait is honest about the polling: it covers the
 * request's whole life on Drive plus the allowance the carrier adds, never an instant answer.
 */
@Singleton
class DriveCommandSendManager internal constructor(
    private val repository: CrossDeviceTransferRepository,
    private val snapshots: DriveQueueSnapshots,
    private val trustStore: DriveCommandTrustStore,
    private val keyStore: DeviceExchangeE2eKeyStore,
    private val identity: LocalDeviceIdentitySource,
    private val random: E2eRandom,
) {

    @Inject
    constructor(
        repository: CrossDeviceTransferRepository,
        snapshots: DriveQueueSnapshots,
        trustStore: DriveCommandTrustStore,
        keyStore: DeviceExchangeE2eKeyStore,
        identity: LocalDeviceIdentitySource
    ) : this(repository, snapshots, trustStore, keyStore, identity, E2eRandom.secure)

    suspend fun exchange(outbound: DriveCommandOutbound): RemoteSendOutcome {
        if (!DrivePacketNames.isSafePacketId(outbound.requestId)) return RemoteSendOutcome.NotSent
        val self = identity.current()
        val selfKey = keyStore.keyFor(self.deviceId)
        val targetKey = outbound.targetKem?.let(E2eDeviceKey::decodeKem)
        val state = trustStore.state(self.deviceId, outbound.targetDeviceId, outbound.targetKem)
        return when {
            selfKey == null -> RemoteSendOutcome.NotSent
            // A record without a usable key is never a recipient, and a changed key is never sealed to (item HI).
            state == DriveCommandTrustState.E2E_MISSING || targetKey == null ->
                RemoteSendOutcome.ServerRefused(REASON_E2E_MISSING)
            state == DriveCommandTrustState.KEY_CHANGED -> RemoteSendOutcome.ServerRefused(REASON_KEY_CHANGED)
            else -> send(outbound, self, E2eSelf(self.deviceId, selfKey), targetKey)
        }
    }

    /**
     * How the Drive record of [targetDeviceId] stands for a command, judged exactly as [exchange] judges it, so
     * the C1 row and the send never disagree: the first look pins the key, a later different key is `key-changed`.
     */
    suspend fun sealState(targetDeviceId: String, targetKem: String?): ExchangeSealState {
        val state = trustStore.state(identity.current().deviceId, targetDeviceId, targetKem)
        return when {
            state == DriveCommandTrustState.E2E_MISSING || targetKem?.let(E2eDeviceKey::decodeKem) == null ->
                ExchangeSealState.E2E_MISSING
            state == DriveCommandTrustState.KEY_CHANGED -> ExchangeSealState.KEY_CHANGED
            else -> ExchangeSealState.TRUSTED
        }
    }

    private suspend fun send(
        outbound: DriveCommandOutbound,
        self: LocalDeviceIdentity,
        sender: E2eSelf,
        targetKey: ByteArray
    ): RemoteSendOutcome = coroutineScope {
        val box = E2eSealedBox.seal(
            outbound.payload,
            E2eSealedBox.commandContext(outbound.requestId),
            sender,
            listOf(E2eRecipient(outbound.targetDeviceId, targetKey)),
            random,
        )
        val manifest = DriveCommandPackets.request(
            packetId = outbound.requestId,
            createdAtEpochMs = System.currentTimeMillis(),
            sender = DriveCommandParty(sender.deviceId, self.displayName),
            target = DriveCommandParty(outbound.targetDeviceId, outbound.targetDeviceName),
            command = box.toString()
        )
        val ttlSeconds = CrossDevicePacketExpiry.COMMAND_REQUEST_TTL_SECONDS
        val answered = CompletableDeferred<RemoteSendOutcome>()
        // The queue keeps only the last listing, so the watcher is in place before the request is written.
        val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
            snapshots.snapshots.collect { snapshot -> resultOf(snapshot, outbound, sender)?.let(answered::complete) }
        }
        try {
            // The demand holds the poll at its active interval for the whole wait (item CQ, rule 24).
            snapshots.acquire(PollDemand.ACTIVE).use {
                val published = repository.publishPacket(manifest, emptyList()).isSuccess
                when {
                    !published -> RemoteSendOutcome.NotSent
                    else -> withTimeoutOrNull(waitMillis(ttlSeconds, outbound.extraWaitSeconds)) {
                        answered.await()
                    } ?: RemoteSendOutcome.TimedOut
                }
            }
        } finally {
            watcher.cancel()
        }
    }

    private suspend fun resultOf(
        snapshot: CrossDeviceQueueSnapshot,
        outbound: DriveCommandOutbound,
        sender: E2eSelf
    ): RemoteSendOutcome? {
        val entry = snapshot.entries.firstOrNull {
            it.manifest.payloadKind == CrossDevicePayloadKind.COMMAND_RESULT &&
                it.manifest.inReplyTo == outbound.requestId &&
                it.manifest.senderDeviceId == outbound.targetDeviceId &&
                it.manifest.targetDeviceId == sender.deviceId
        } ?: return null
        // The controller owns the deletion of a received result, opened or not (item HJ).
        repository.deletePacket(entry).onFailure { error ->
            error.rethrowIfCancellation()
            Timber.w(error, "Drive command result %s not deleted", entry.packetId)
        }
        val box = entry.manifest.result?.let { raw -> runCatching { JsonParser.parseString(raw) }.getOrNull() }
        val opened = box?.let {
            val sealing = ExchangeSealing(
                self = sender,
                recipients = emptyList(),
                states = emptyMap(),
                trusted = trustStore.trusted(sender.deviceId)
            )
            E2eSealedBox.open(it, E2eSealedBox.commandResultContext(outbound.requestId), sender, sealing::trusts)
        } as? E2eOpenResult.Opened
        return opened
            ?.takeIf { it.from == outbound.targetDeviceId }
            ?.let { RemoteCommandRequestCodec.answer(it.payload) }
            ?: RemoteSendOutcome.SealedFailed
    }

    companion object {
        const val REASON_E2E_MISSING = "e2e-missing"
        const val REASON_KEY_CHANGED = "key-changed"

        /**
         * Rule 24: the wait covers the request's whole life on Drive plus the 900 s polling allowance on top,
         * and for a `device-power` verb plus rule 22's `effectiveWait` (`ttlSeconds + 900 + effectiveWait`).
         */
        internal fun waitMillis(ttlSeconds: Long, extraWaitSeconds: Long = 0L): Long =
            TimeUnit.SECONDS.toMillis(ttlSeconds + WAIT_ALLOWANCE_SECONDS + extraWaitSeconds.coerceAtLeast(0L))

        private const val WAIT_ALLOWANCE_SECONDS = 900L
        private const val MILLIS_PER_MINUTE = 60_000L

        /** The `{n}` of `waiting-gd` (WINDOW.md C2): the same wait the send times out on, in whole minutes. */
        fun waitMinutes(extraWaitSeconds: Long = 0L): Long {
            val waitMs = waitMillis(CrossDevicePacketExpiry.COMMAND_REQUEST_TTL_SECONDS, extraWaitSeconds)
            return (waitMs + MILLIS_PER_MINUTE - 1L) / MILLIS_PER_MINUTE
        }

        /** Default `{n}` of `waiting-gd` for an ordinary command without extra power wait. */
        val WAIT_MINUTES: Long = waitMinutes()
    }
}
