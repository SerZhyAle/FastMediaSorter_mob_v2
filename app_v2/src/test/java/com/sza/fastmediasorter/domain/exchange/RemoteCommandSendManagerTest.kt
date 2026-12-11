package com.sza.fastmediasorter.domain.exchange

import com.google.gson.JsonObject
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeEnvelope
import com.sza.fastmediasorter.data.remote.exchange.ExchangeSealing
import com.sza.fastmediasorter.data.remotecontrol.RemoteCommandBench
import com.sza.fastmediasorter.data.security.e2e.E2eBytes
import com.sza.fastmediasorter.data.security.e2e.E2eRandom
import com.sza.fastmediasorter.data.security.e2e.E2eVectorsGenerator
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandAnswer
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteCommandRequestCodec
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteSendOutcome
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** The controller half against this product's own target: a request out, a `command-result` back (item GC). */
class RemoteCommandSendManagerTest {

    private val bench = RemoteCommandBench()
    private val wire = FakeWire()
    private val targetKem = E2eBytes.b64url(E2eVectorsGenerator.deviceKey(RemoteCommandBench.TARGET).publicKey)
    private val controllerSealing = ExchangeSealing(
        bench.controller,
        emptyList(),
        emptyMap(),
        mapOf(bench.target.deviceId to targetKem),
    )
    private val sender = RemoteCommandSendManager(wire, { controllerSealing }, E2eRandom.secure)

    @Test
    fun `a granted verb answered by the target is read from its box`() = runBlocking {
        bench.listenAndGrant()
        wire.reply = { request -> asDelivered(requireNotNull(bench.answer(asReceived(request))).envelope) }

        val outcome = sender.exchange(outbound())

        outcome as RemoteSendOutcome.Answered
        assertEquals(RemoteCommandAnswer.STATUS_DONE, outcome.status)
        assertEquals(bench.safeVerb.spec.name, outcome.data?.get("value")?.asString)
    }

    @Test
    fun `a clear reason of the server ends the wait with it`() = runBlocking {
        wire.reply = { clearRefusal(it, "unavailable") }

        assertEquals(RemoteSendOutcome.ServerRefused("unavailable"), sender.exchange(outbound()))
    }

    @Test
    fun `an answer to another request id is ignored and the wait runs out`() = runBlocking {
        wire.reply = { clearRefusal(it, "unavailable", requestId = "somebody-else") }

        assertEquals(RemoteSendOutcome.TimedOut, sender.exchange(outbound(waitMillis = SHORT_WAIT_MS)))
    }

    @Test
    fun `an answer sealed for another request does not open`() = runBlocking {
        bench.listenAndGrant()
        wire.reply = { request ->
            val other = bench.frame(bench.payload(), requestId = "req-other")
            val foreign = requireNotNull(bench.answer(other)).envelope
            DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_COMMAND_RESULT) {
                addProperty(
                    RemoteCommandAnswerManager.KEY_REQUEST_ID,
                    request.string(RemoteCommandAnswerManager.KEY_REQUEST_ID),
                )
                addProperty(RemoteCommandAnswerManager.KEY_FROM_DEVICE_ID, bench.target.deviceId)
                add(RemoteCommandAnswerManager.KEY_BOX, foreign.members.get(RemoteCommandAnswerManager.KEY_BOX))
            }
        }

        assertEquals(RemoteSendOutcome.SealedFailed, sender.exchange(outbound()))
    }

    @Test
    fun `with no live stream nothing is sent`() = runTest {
        wire.accepts = false

        assertEquals(RemoteSendOutcome.NotSent, sender.exchange(outbound()))
    }

    @Test
    fun `a target whose key is not trusted is never asked`() = runBlocking {
        val outbound = RemoteCommandOutbound(ENTRY, "stranger", targetKem, REQUEST_ID, payload(), SHORT_WAIT_MS)

        assertEquals(RemoteSendOutcome.NotSent, sender.exchange(outbound))
        assertEquals(0, wire.sent)
    }

    private fun payload() = requireNotNull(
        RemoteCommandRequestCodec.payload(bench.safeVerb.spec.name, JsonObject(), bench.clockMs),
    )

    private fun outbound(waitMillis: Long = LONG_WAIT_MS) =
        RemoteCommandOutbound(ENTRY, bench.target.deviceId, targetKem, REQUEST_ID, payload(), waitMillis)

    // The server forwards a request with `fromDeviceId` added.
    private fun asReceived(request: DeviceExchangeEnvelope) =
        DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_COMMAND_REQUEST) {
            request.members.entrySet().forEach { (key, value) -> add(key, value) }
            addProperty(RemoteCommandAnswerManager.KEY_FROM_DEVICE_ID, bench.controller.deviceId)
        }

    // The server forwards a result with `fromDeviceId` in place of `toDeviceId`.
    private fun asDelivered(result: DeviceExchangeEnvelope) =
        DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_COMMAND_RESULT) {
            result.members.entrySet()
                .filter { it.key != RemoteCommandAnswerManager.KEY_TO_DEVICE_ID }
                .forEach { (key, value) -> add(key, value) }
            addProperty(RemoteCommandAnswerManager.KEY_FROM_DEVICE_ID, bench.target.deviceId)
        }

    private fun clearRefusal(request: DeviceExchangeEnvelope, reason: String, requestId: String? = null) =
        DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_COMMAND_RESULT) {
            addProperty(
                RemoteCommandAnswerManager.KEY_REQUEST_ID,
                requestId ?: request.string(RemoteCommandAnswerManager.KEY_REQUEST_ID),
            )
            addProperty(RemoteCommandAnswerManager.KEY_FROM_DEVICE_ID, bench.target.deviceId)
            addProperty(DeviceExchangeEnvelope.KEY_REASON, reason)
        }

    private class FakeWire : RemoteCommandWire {
        private val results = MutableSharedFlow<DeviceExchangeEnvelope>(extraBufferCapacity = 4)
        override val incoming: List<Flow<DeviceExchangeEnvelope>> = listOf(results)
        override val keepOpen: Flow<*> = flow<Unit> { awaitCancellation() }
        var reply: (DeviceExchangeEnvelope) -> DeviceExchangeEnvelope? = { null }
        var accepts = true
        var sent = 0

        override suspend fun send(identity: String, envelope: DeviceExchangeEnvelope): Boolean {
            if (accepts) {
                sent++
                reply(envelope)?.let(results::tryEmit)
            }
            return accepts
        }
    }

    private companion object {
        const val REQUEST_ID = "req-0001"
        const val SHORT_WAIT_MS = 200L
        const val LONG_WAIT_MS = 5_000L
        val ENTRY = DeviceExchangeAccountEntry(
            host = "exchange.test",
            port = 4000,
            login = "owner",
            deviceId = "dev-controller",
            pinnedCertificate = null,
        )
    }
}
