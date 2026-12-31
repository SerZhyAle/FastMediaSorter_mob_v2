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
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.remoteschedule.RemoteScheduleCodec
import com.sza.fastmediasorter.domain.remoteschedule.RemoteScheduleDefinition
import com.sza.fastmediasorter.domain.remoteschedule.RemoteScheduleHistoryResult
import com.sza.fastmediasorter.domain.remoteschedule.RemoteScheduleListResult
import com.sza.fastmediasorter.domain.remoteschedule.RemoteScheduleOutcome
import com.sza.fastmediasorter.domain.remoteschedule.RemoteSchedulePlacesResult
import com.sza.fastmediasorter.domain.remoteschedule.RemoteScheduleRunResult
import com.sza.fastmediasorter.domain.remoteschedule.RemoteScheduleSaveResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** One remote-schedule request ready to seal and send over the exchange control stream. */
class RemoteScheduleOutbound(
    val entry: DeviceExchangeAccountEntry,
    val targetDeviceId: String,
    val targetKem: String?,
    val requestId: String,
    val payload: JsonObject,
    val waitMillis: Long = RemoteScheduleSendManager.DEFAULT_WAIT_MS,
)

/**
 * Requester client for `DEVICE-EXCHANGE` 1.15 items `FQ` and `FR`: validates the 65536-byte clear payload limit,
 * verifies the recipient's trusted E2E key before sending, seals under `schedule:<requestId>`, supports concurrent
 * in-flight requests, waits up to 90 seconds, and strictly verifies `requestId`, `fromDeviceId`, and
 * `schedule-result:<requestId>` on the answer.
 */
@Singleton
@Suppress("TooManyFunctions")
class RemoteScheduleSendManager internal constructor(
    private val wire: RemoteScheduleWire,
    private val sealingOf: suspend (DeviceExchangeAccountEntry) -> ExchangeSealing,
    private val random: E2eRandom,
    private val idGenerator: () -> String,
) {

    @Inject
    constructor(wire: ExchangeRemoteScheduleWire, e2e: ExchangeE2eRepository) :
        this(wire, e2e::trustedSealing, E2eRandom.secure, { UUID.randomUUID().toString() })

    suspend fun fetchPlaces(
        entry: DeviceExchangeAccountEntry,
        target: SftpRendezvousDevice,
    ): RemoteScheduleOutcome<RemoteSchedulePlacesResult> = exchange(
        entry,
        target,
        RemoteScheduleCodec.encodePlacesRequest(),
        RemoteScheduleCodec::decodePlacesResponse,
    )

    suspend fun fetchList(
        entry: DeviceExchangeAccountEntry,
        target: SftpRendezvousDevice,
    ): RemoteScheduleOutcome<RemoteScheduleListResult> = exchange(
        entry,
        target,
        RemoteScheduleCodec.encodeListRequest(),
        RemoteScheduleCodec::decodeListResponse,
    )

    suspend fun createOperation(
        entry: DeviceExchangeAccountEntry,
        target: SftpRendezvousDevice,
        definition: RemoteScheduleDefinition,
    ): RemoteScheduleOutcome<RemoteScheduleSaveResult> = exchange(
        entry,
        target,
        RemoteScheduleCodec.encodeCreateRequest(definition),
        RemoteScheduleCodec::decodeSaveResponse,
    )

    suspend fun updateOperation(
        entry: DeviceExchangeAccountEntry,
        target: SftpRendezvousDevice,
        operationId: String,
        original: RemoteScheduleDefinition,
        edited: RemoteScheduleDefinition,
    ): RemoteScheduleOutcome<RemoteScheduleSaveResult> = exchange(
        entry,
        target,
        RemoteScheduleCodec.encodeUpdateRequest(operationId, original, edited),
        RemoteScheduleCodec::decodeSaveResponse,
    )

    suspend fun toggleEnabled(
        entry: DeviceExchangeAccountEntry,
        target: SftpRendezvousDevice,
        operationId: String,
        enabled: Boolean,
    ): RemoteScheduleOutcome<RemoteScheduleSaveResult> = exchange(
        entry,
        target,
        RemoteScheduleCodec.encodeToggleEnabledRequest(operationId, enabled),
        RemoteScheduleCodec::decodeSaveResponse,
    )

    suspend fun deleteOperation(
        entry: DeviceExchangeAccountEntry,
        target: SftpRendezvousDevice,
        operationId: String,
    ): RemoteScheduleOutcome<Unit> = exchange(
        entry,
        target,
        RemoteScheduleCodec.encodeDeleteRequest(operationId),
        RemoteScheduleCodec::decodeDeleteResponse,
    )

    suspend fun runOperation(
        entry: DeviceExchangeAccountEntry,
        target: SftpRendezvousDevice,
        operationId: String,
    ): RemoteScheduleOutcome<RemoteScheduleRunResult> = exchange(
        entry,
        target,
        RemoteScheduleCodec.encodeRunRequest(operationId),
        RemoteScheduleCodec::decodeRunResponse,
    )

    suspend fun fetchHistory(
        entry: DeviceExchangeAccountEntry,
        target: SftpRendezvousDevice,
        operationId: String,
        limit: Int = RemoteScheduleCodec.DEFAULT_HISTORY_LIMIT,
    ): RemoteScheduleOutcome<RemoteScheduleHistoryResult> = exchange(
        entry,
        target,
        RemoteScheduleCodec.encodeHistoryRequest(operationId, limit),
        RemoteScheduleCodec::decodeHistoryResponse,
    )

    suspend fun <T> exchange(
        entry: DeviceExchangeAccountEntry,
        target: SftpRendezvousDevice,
        payload: JsonObject,
        decode: (JsonObject) -> RemoteScheduleOutcome<T>,
        waitMillis: Long = DEFAULT_WAIT_MS,
    ): RemoteScheduleOutcome<T> = exchange(
        RemoteScheduleOutbound(entry, target.deviceId, target.e2eKem, idGenerator(), payload, waitMillis),
        decode,
    )

    suspend fun <T> exchange(
        outbound: RemoteScheduleOutbound,
        decode: (JsonObject) -> RemoteScheduleOutcome<T>,
    ): RemoteScheduleOutcome<T> {
        val validRequest = REQUEST_ID_PATTERN.matches(outbound.requestId) &&
            RemoteScheduleCodec.fitsSizeLimit(outbound.payload)
        return if (!validRequest) {
            RemoteScheduleOutcome.PayloadTooLarge
        } else {
            when (val framed = frame(outbound)) {
                is FrameResult.Failure -> framed.outcome
                is FrameResult.Ready -> sendAndAwait(outbound, framed.envelope, decode)
            }
        }
    }

    private suspend fun <T> sendAndAwait(
        outbound: RemoteScheduleOutbound,
        request: DeviceExchangeEnvelope,
        decode: (JsonObject) -> RemoteScheduleOutcome<T>,
    ): RemoteScheduleOutcome<T> = coroutineScope {
        val answered = CompletableDeferred<RemoteScheduleOutcome<T>>()
        val listeners = wire.incoming.map { flow ->
            launch(start = CoroutineStart.UNDISPATCHED) {
                flow.collect { envelope -> read(envelope, outbound, decode)?.let(answered::complete) }
            }
        }
        val hold = launch(start = CoroutineStart.UNDISPATCHED) { wire.keepOpen.collect { } }
        try {
            if (write(outbound.entry.identity, request)) {
                withTimeoutOrNull(outbound.waitMillis) { answered.await() } ?: RemoteScheduleOutcome.TimedOut
            } else {
                RemoteScheduleOutcome.NotSent
            }
        } finally {
            hold.cancel()
            listeners.forEach { it.cancel() }
        }
    }

    private sealed interface FrameResult {
        class Ready(val envelope: DeviceExchangeEnvelope) : FrameResult
        class Failure(val outcome: RemoteScheduleOutcome<Nothing>) : FrameResult
    }

    private suspend fun frame(outbound: RemoteScheduleOutbound): FrameResult {
        val sealing = sealingOf(outbound.entry)
        val self = sealing.self
        val key = outbound.targetKem?.let(E2eDeviceKey::decodeKem)
        return when {
            self == null || key == null -> FrameResult.Failure(RemoteScheduleOutcome.E2eMissing)
            !sealing.trusts(outbound.targetDeviceId, key) -> {
                val failure = if (sealing.knowsOtherKey(outbound.targetDeviceId, key)) {
                    RemoteScheduleOutcome.KeyChanged
                } else {
                    RemoteScheduleOutcome.E2eMissing
                }
                FrameResult.Failure(failure)
            }
            else -> FrameResult.Ready(sealRequestEnvelope(outbound, self, key))
        }
    }

    private fun sealRequestEnvelope(
        outbound: RemoteScheduleOutbound,
        self: com.sza.fastmediasorter.data.security.e2e.E2eSelf,
        key: ByteArray,
    ): DeviceExchangeEnvelope {
        val box = E2eSealedBox.seal(
            outbound.payload,
            E2eSealedBox.scheduleContext(outbound.requestId),
            self,
            listOf(E2eRecipient(outbound.targetDeviceId, key)),
            random,
        )
        return DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_SCHEDULE_REQUEST) {
            addProperty(KEY_TO_DEVICE_ID, outbound.targetDeviceId)
            addProperty(KEY_REQUEST_ID, outbound.requestId)
            add(KEY_BOX, box)
        }
    }

    private suspend fun write(identity: String, frame: DeviceExchangeEnvelope): Boolean =
        withTimeoutOrNull(WRITE_WAIT_MS) {
            while (!wire.send(identity, frame)) delay(WRITE_RETRY_MS)
            true
        } ?: false

    private suspend fun <T> read(
        envelope: DeviceExchangeEnvelope,
        outbound: RemoteScheduleOutbound,
        decode: (JsonObject) -> RemoteScheduleOutcome<T>,
    ): RemoteScheduleOutcome<T>? {
        if (!isAnswerTo(envelope, outbound)) return null
        val box = envelope.members.get(KEY_BOX)
        val reason = envelope.string(DeviceExchangeEnvelope.KEY_REASON)
        return when {
            box != null && reason == null -> open(box, outbound, decode)
            box == null && reason != null -> RemoteScheduleOutcome.ServerRefused(reason)
            else -> null
        }
    }

    private fun isAnswerTo(envelope: DeviceExchangeEnvelope, outbound: RemoteScheduleOutbound): Boolean =
        envelope.type == DeviceExchangeEnvelope.TYPE_SCHEDULE_RESULT &&
            envelope.string(KEY_REQUEST_ID) == outbound.requestId &&
            envelope.string(KEY_FROM_DEVICE_ID) == outbound.targetDeviceId

    private suspend fun <T> open(
        box: JsonElement,
        outbound: RemoteScheduleOutbound,
        decode: (JsonObject) -> RemoteScheduleOutcome<T>,
    ): RemoteScheduleOutcome<T> {
        val sealing = sealingOf(outbound.entry)
        val opened = sealing.self?.let { self ->
            val context = E2eSealedBox.scheduleResultContext(outbound.requestId)
            E2eSealedBox.open(box, context, self, sealing::trusts) as? E2eOpenResult.Opened
        }
        val payload = opened?.takeIf { it.from == outbound.targetDeviceId }?.payload
            ?: return RemoteScheduleOutcome.SealedFailed
        return decode(payload)
    }

    companion object {
        const val KEY_TO_DEVICE_ID = "toDeviceId"
        const val KEY_FROM_DEVICE_ID = "fromDeviceId"
        const val KEY_REQUEST_ID = "requestId"
        const val KEY_BOX = "box"
        const val DEFAULT_WAIT_MS = 90_000L
        private const val WRITE_WAIT_MS = 15_000L
        private const val WRITE_RETRY_MS = 500L
        private val REQUEST_ID_PATTERN = Regex("^[A-Za-z0-9_-]{1,64}$")
    }
}
