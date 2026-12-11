package com.sza.fastmediasorter.domain.exchange

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeEnvelope
import com.sza.fastmediasorter.data.remote.exchange.ExchangeSealing
import com.sza.fastmediasorter.data.repository.ExchangeE2eRepository
import com.sza.fastmediasorter.data.security.e2e.E2eDeviceKey
import com.sza.fastmediasorter.data.security.e2e.E2eOpenResult
import com.sza.fastmediasorter.data.security.e2e.E2eRandom
import com.sza.fastmediasorter.data.security.e2e.E2eRecipient
import com.sza.fastmediasorter.data.security.e2e.E2eSealedBox
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteCommandRequestCodec
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteSendOutcome
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton

/** One request ready to leave: to [targetDeviceId], whose listed key is [targetKem], through [entry]. */
class RemoteCommandOutbound(
    val entry: DeviceExchangeAccountEntry,
    val targetDeviceId: String,
    val targetKem: String?,
    val requestId: String,
    val payload: JsonObject,
    val waitMillis: Long,
)

/**
 * The controller half of REMOTE-CONTROL on the wire (DEVICE-EXCHANGE 1.18 items GC and GD): seals a request to the
 * one device asked, writes it on a live control stream of its entry, and waits a bounded time for the
 * `command-result` of that device and request id.
 */
@Singleton
class RemoteCommandSendManager internal constructor(
    private val wire: RemoteCommandWire,
    private val sealingOf: suspend (DeviceExchangeAccountEntry) -> ExchangeSealing,
    private val random: E2eRandom,
) {

    @Inject
    constructor(wire: ExchangeRemoteCommandWire, e2e: ExchangeE2eRepository) :
        this(wire, e2e::trustedSealing, E2eRandom.secure)

    suspend fun exchange(outbound: RemoteCommandOutbound): RemoteSendOutcome {
        val request = frame(outbound) ?: return RemoteSendOutcome.NotSent
        return coroutineScope {
            val answered = CompletableDeferred<RemoteSendOutcome>()
            // The event flows keep no replay: every listener is in place before the request is written.
            val listeners = wire.incoming.map { flow ->
                launch(start = CoroutineStart.UNDISPATCHED) {
                    flow.collect { envelope -> read(envelope, outbound)?.let(answered::complete) }
                }
            }
            val hold = launch(start = CoroutineStart.UNDISPATCHED) { wire.keepOpen.collect { } }
            try {
                if (write(outbound.entry.identity, request)) {
                    withTimeoutOrNull(outbound.waitMillis) { answered.await() } ?: RemoteSendOutcome.TimedOut
                } else {
                    RemoteSendOutcome.NotSent
                }
            } finally {
                hold.cancel()
                listeners.forEach { it.cancel() }
            }
        }
    }

    // Sealed only to a key this phone already trusts for the target (item GD); anything else is never asked.
    private suspend fun frame(outbound: RemoteCommandOutbound): DeviceExchangeEnvelope? {
        val sealing = sealingOf(outbound.entry)
        val key = outbound.targetKem?.let(E2eDeviceKey::decodeKem)
            ?.takeIf { sealing.trusts(outbound.targetDeviceId, it) }
        return sealing.self?.let { self ->
            key?.let {
                val box = E2eSealedBox.seal(
                    outbound.payload,
                    E2eSealedBox.commandContext(outbound.requestId),
                    self,
                    listOf(E2eRecipient(outbound.targetDeviceId, it)),
                    random,
                )
                DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_COMMAND_REQUEST) {
                    addProperty(RemoteCommandAnswerManager.KEY_TO_DEVICE_ID, outbound.targetDeviceId)
                    addProperty(RemoteCommandAnswerManager.KEY_REQUEST_ID, outbound.requestId)
                    add(RemoteCommandAnswerManager.KEY_BOX, box)
                }
            }
        }
    }

    // The stream may be between two connects (the tunnel taking it back, a watcher opening), so the write waits.
    private suspend fun write(identity: String, frame: DeviceExchangeEnvelope): Boolean =
        withTimeoutOrNull(WRITE_WAIT_MS) {
            while (!wire.send(identity, frame)) delay(WRITE_RETRY_MS)
            true
        } ?: false

    // Item GC: matched by requestId and fromDeviceId, and read as exactly one of `box` and `reason`.
    private suspend fun read(envelope: DeviceExchangeEnvelope, outbound: RemoteCommandOutbound): RemoteSendOutcome? {
        if (!isAnswerTo(envelope, outbound)) return null
        val box = envelope.members.get(RemoteCommandAnswerManager.KEY_BOX)
        val reason = envelope.string(DeviceExchangeEnvelope.KEY_REASON)
        return when {
            box != null && reason == null -> open(box, outbound)
            box == null && reason != null -> RemoteSendOutcome.ServerRefused(reason)
            else -> null
        }
    }

    private fun isAnswerTo(envelope: DeviceExchangeEnvelope, outbound: RemoteCommandOutbound): Boolean =
        envelope.type == DeviceExchangeEnvelope.TYPE_COMMAND_RESULT &&
            envelope.string(RemoteCommandAnswerManager.KEY_REQUEST_ID) == outbound.requestId &&
            envelope.string(RemoteCommandAnswerManager.KEY_FROM_DEVICE_ID) == outbound.targetDeviceId

    private suspend fun open(box: JsonElement, outbound: RemoteCommandOutbound): RemoteSendOutcome {
        val sealing = sealingOf(outbound.entry)
        val opened = sealing.self?.let { self ->
            val context = E2eSealedBox.commandResultContext(outbound.requestId)
            E2eSealedBox.open(box, context, self, sealing::trusts) as? E2eOpenResult.Opened
        }
        return opened?.takeIf { it.from == outbound.targetDeviceId }
            ?.let { RemoteCommandRequestCodec.answer(it.payload) }
            ?: RemoteSendOutcome.SealedFailed
    }

    private companion object {
        const val WRITE_WAIT_MS = 15_000L
        const val WRITE_RETRY_MS = 500L
    }
}
