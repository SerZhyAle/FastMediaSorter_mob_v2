package com.sza.fastmediasorter.domain.exchange

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.sza.core.exchange.circle.CircleMembershipState
import com.sza.core.exchange.circle.CircleMode
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeEnvelope
import com.sza.fastmediasorter.data.remote.exchange.ExchangeSealing
import com.sza.fastmediasorter.data.security.e2e.E2eBytes
import com.sza.fastmediasorter.data.security.e2e.E2eDeviceKey
import com.sza.fastmediasorter.data.security.e2e.E2eOpenResult
import com.sza.fastmediasorter.data.security.e2e.E2eRandom
import com.sza.fastmediasorter.data.security.e2e.E2eRecipient
import com.sza.fastmediasorter.data.security.e2e.E2eSealedBox
import com.sza.fastmediasorter.data.security.e2e.E2eSelf
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.remotecontrol.DecideRemoteCommandUseCase
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandAnswer
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandLogEntry
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandRequest
import com.sza.fastmediasorter.domain.remotecontrol.RemoteControlRepository
import com.sza.fastmediasorter.domain.remotecontrol.RemoteControllerDirectory
import com.sza.fastmediasorter.domain.remotecontrol.RemoteControllerKey
import com.sza.fastmediasorter.domain.remotecontrol.RemoteControllerMembership
import com.sza.fastmediasorter.domain.remotecontrol.RemoteDecision
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTransport
import kotlinx.coroutines.flow.first
import java.time.Instant
import java.time.format.DateTimeParseException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Enriches [base] with `circle-v1` membership verification for [scope].
 * In `strict` mode returns [base] unchanged. In `personal` mode, fails closed when [devices] is absent,
 * marks removed/key-changed/invalid `circle-v1` peers as rejected, and leaves non-circle peers unverified.
 */
internal fun enrichCircleSealing(
    base: ExchangeSealing,
    circleState: CircleMembershipState,
    devices: List<SftpRendezvousDevice>?,
    scope: ByteArray,
    isVerifiedMember: (CircleMembershipState, SftpRendezvousDevice, ByteArray) -> Boolean,
): ExchangeSealing {
    if (circleState.mode != CircleMode.PERSONAL) return base
    val verified = LinkedHashSet<String>()
    val rejected = LinkedHashSet<String>(circleState.removedDeviceIds)
    val products = LinkedHashMap<String, String>()
    devices.orEmpty().forEach { device ->
        products[device.deviceId] = device.product
        val kemBytes = device.e2eKem?.let(E2eDeviceKey::decodeKem)
        val pinnedMismatch = circleState.trusted[device.deviceId]?.let { it != device.e2eKem } == true
        val keyChanged = pinnedMismatch || (kemBytes != null && base.knowsOtherKey(device.deviceId, kemBytes))
        val claimsCircle = device.circle != null ||
            SftpRendezvousDevice.CAPABILITY_CIRCLE_V1 in device.capabilities
        when {
            device.deviceId in circleState.removedDeviceIds || keyChanged -> rejected += device.deviceId
            kemBytes != null && base.trusts(device.deviceId, kemBytes) &&
                isVerifiedMember(circleState, device, scope) -> verified += device.deviceId
            claimsCircle -> rejected += device.deviceId
        }
    }
    return base.copyWithCircle(
        products = products,
        circleMode = CircleMode.PERSONAL,
        verifiedCircleMembers = verified,
        rejectedCircleMembers = rejected,
    )
}
class RemoteCommandReply(
    val envelope: DeviceExchangeEnvelope,
    val afterAnswer: (suspend () -> Unit)?,

    /** The decision refused the request, so the log line is the answer of record (DEVICE-EXCHANGE 1.30 item HJ). */
    val refused: Boolean = false
)

/** A box opened on arrival, so a withdrawal can be routed around the serial queue (REMOTE-CONTROL rule 12). */
class RemoteOpenedCommand internal constructor(
    internal val requestId: String,
    internal val opened: E2eOpenResult.Opened,
    internal val self: E2eSelf,
    internal val transport: RemoteTransport,
    internal val sealing: suspend () -> ExchangeSealing,
    val outOfBand: Boolean,
)

/** One request after its turn: the reply is ready, or it waits for a person off the serial queue. */
sealed interface RemoteCommandTurn {
    class Ready(val reply: RemoteCommandReply) : RemoteCommandTurn

    class Waiting(val reply: suspend () -> RemoteCommandReply) : RemoteCommandTurn
}

/**
 * One `command-request` frame (DEVICE-EXCHANGE 1.18 item GC) from box to sealed answer. The box is opened under
 * `command:<requestId>` of the frame it came in. The opened `from` is the only controller identity
 * available to the target (REMOTE-CONTROL rule 4).
 */
@Singleton
class RemoteCommandAnswerManager internal constructor(
    private val decide: DecideRemoteCommandUseCase,
    private val repository: RemoteControlRepository,
    private val random: E2eRandom,
    private val now: () -> Long,
) {

    @Inject
    constructor(decide: DecideRemoteCommandUseCase, repository: RemoteControlRepository) :
        this(decide, repository, E2eRandom.secure, System::currentTimeMillis)

    /**
     * [sealing] is read anew for every check, so a controller removed from the account between two requests is
     * judged by the trust kept now. Null when the box did not open: nothing is sent and the log says `sealed-failed`.
     */
    suspend fun answer(envelope: DeviceExchangeEnvelope, sealing: suspend () -> ExchangeSealing): RemoteCommandReply? =
        answer(envelope, RemoteTransport.SERVER, sealing)

    suspend fun answer(
        envelope: DeviceExchangeEnvelope,
        transport: RemoteTransport,
        sealing: suspend () -> ExchangeSealing,
    ): RemoteCommandReply? = open(envelope, transport, sealing)?.let { command ->
        when (val turn = take(command)) {
            is RemoteCommandTurn.Ready -> turn.reply
            is RemoteCommandTurn.Waiting -> turn.reply()
        }
    }

    /** Opens the box on arrival; null when it did not open, and the log says `sealed-failed`. */
    suspend fun open(
        envelope: DeviceExchangeEnvelope,
        transport: RemoteTransport,
        sealing: suspend () -> ExchangeSealing,
    ): RemoteOpenedCommand? {
        val requestId = envelope.string(KEY_REQUEST_ID)?.takeIf(REQUEST_ID::matches)
        val current = sealing()
        val self = current.self
        val opened = if (requestId != null && self != null) {
            val context = E2eSealedBox.commandContext(requestId)
            E2eSealedBox.open(envelope.members.get(KEY_BOX), context, self, current::trusts) as? E2eOpenResult.Opened
        } else {
            null
        }
        if (opened == null || requestId == null || self == null) {
            repository.appendLog(sealedFailed())
            return null
        }
        val verb = readRequest(requestId, opened.from, opened.payload, transport)?.verb
        val outOfBand = verb != null && decide.isOutOfBand(verb)
        return RemoteOpenedCommand(requestId, opened, self, transport, sealing, outOfBand)
    }

    /** Judges an opened request on its turn; a waiting one is sealed when its final answer comes. */
    suspend fun take(command: RemoteOpenedCommand): RemoteCommandTurn {
        val decision = decision(command.requestId, command.opened, command.transport, command.sealing)
        val pending = decision.pending
        return if (pending == null) {
            RemoteCommandTurn.Ready(seal(command, decision))
        } else {
            RemoteCommandTurn.Waiting { seal(command, RemoteDecision(pending())) }
        }
    }

    private fun seal(command: RemoteOpenedCommand, decision: RemoteDecision): RemoteCommandReply {
        val box = E2eSealedBox.seal(
            answerPayload(decision.answer),
            E2eSealedBox.commandResultContext(command.requestId),
            command.self,
            listOf(E2eRecipient(command.opened.from, command.opened.fromKey)),
            random,
        )
        val result = DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_COMMAND_RESULT) {
            addProperty(KEY_TO_DEVICE_ID, command.opened.from)
            addProperty(KEY_REQUEST_ID, command.requestId)
            add(KEY_BOX, box)
        }
        return RemoteCommandReply(result, decision.afterAnswer, decision.answer.isRefusal)
    }

    private suspend fun decision(
        requestId: String,
        opened: E2eOpenResult.Opened,
        transport: RemoteTransport,
        sealing: suspend () -> ExchangeSealing,
    ): RemoteDecision {
        val current = sealing()
        val payload = opened.payload
        val version = payload.get(KEY_VERSION)?.takeIf(::isWholeNumber)?.asInt
        val trustedKey = current.trusts(opened.from, opened.fromKey)
        val personalMode = current.isPersonalMode
        val circleRejected = personalMode && (!trustedKey || current.isRejectedCircleMember(opened.from))
        val circleVerified = personalMode && trustedKey && current.isVerifiedCircleMember(opened.from)
        val request = readRequest(requestId, opened.from, payload, transport)?.copy(
            senderProduct = current.productOf(opened.from),
            personalMode = personalMode,
            circleVerified = circleVerified,
            circleRejected = circleRejected,
        )
        val directory = RemoteControllerDirectory { deviceId ->
            val fresh = sealing()
            val stillTrusted = fresh.trusts(deviceId, opened.fromKey)
            val allowed = if (circleVerified) {
                stillTrusted && fresh.isVerifiedCircleMember(deviceId)
            } else {
                stillTrusted && !fresh.isRejectedCircleMember(deviceId)
            }
            if (allowed) RemoteControllerMembership.PRESENT else RemoteControllerMembership.ABSENT
        }
        return when {
            version != null && version > PAYLOAD_VERSION ->
                unread(opened.from, transport, RemoteCommandAnswer.schema(), circleVerified, circleRejected)
            request == null ->
                unread(opened.from, transport, RemoteCommandAnswer.badArgument(), circleVerified, circleRejected)
            else -> decide(request, directory)
        }
    }

    // A payload the decider cannot read is still refused alike to every controller the switch shuts out (rule 8).
    private suspend fun unread(
        controllerId: String,
        transport: RemoteTransport,
        refusal: RemoteCommandAnswer,
        circleVerified: Boolean = false,
        circleRejected: Boolean = false,
    ): RemoteDecision {
        val key = RemoteControllerKey(controllerId, transport)
        val grant = if (!circleRejected && repository.listening.first()) {
            repository.grants.first().firstOrNull { it.key == key }
        } else {
            null
        }
        val answer = if (circleVerified || grant != null) refusal else RemoteCommandAnswer.notPermitted()
        repository.appendLog(
            RemoteCommandLogEntry(
                timeMillis = now(),
                controllerName = grant?.deviceName,
                deviceId = controllerId,
                verified = true,
                verb = null,
                riskClass = null,
                status = answer.status,
                reason = answer.reason,
            ),
        )
        return RemoteDecision(answer)
    }

    private fun sealedFailed() = RemoteCommandLogEntry(
        timeMillis = now(),
        controllerName = null,
        deviceId = "",
        verified = false,
        verb = null,
        riskClass = null,
        status = RemoteCommandLogEntry.STATUS_SEALED_FAILED,
        reason = null,
    )

    companion object {
        const val KEY_REQUEST_ID = "requestId"
        const val KEY_BOX = "box"
        const val KEY_FROM_DEVICE_ID = "fromDeviceId"
        const val KEY_TO_DEVICE_ID = "toDeviceId"
        const val PAYLOAD_VERSION = 1

        /** REMOTE-CONTROL rule 5 and DEVICE-EXCHANGE item GD: the clear payload of a box. */
        const val MAX_PAYLOAD_BYTES = 65_536
        const val MIN_TTL_SECONDS = 10
        const val MAX_TTL_SECONDS = 600
        const val DEFAULT_TTL_SECONDS = 120

        private const val KEY_VERSION = "v"
        private const val KEY_VERB = "verb"
        private const val KEY_ARGS = "args"
        private const val KEY_ISSUED_AT = "issuedAt"
        private const val KEY_TTL_SECONDS = "ttlSeconds"
        private val REQUEST_ID = Regex("[A-Za-z0-9_-]{1,64}")

        /** Null for any member missing, mistyped or out of range; an unknown member is the decider's to refuse. */
        internal fun readRequest(
            requestId: String,
            controllerId: String,
            payload: JsonObject,
            transport: RemoteTransport = RemoteTransport.SERVER,
        ): RemoteCommandRequest? {
            val version = payload.get(KEY_VERSION)?.takeIf(::isWholeNumber)?.asInt
            val verb = payload.get(KEY_VERB)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
            val args = payload.get(KEY_ARGS)?.let { if (it.isJsonObject) it.asJsonObject else null } ?: JsonObject()
            val ttl = payload.get(KEY_TTL_SECONDS)?.let { if (isWholeNumber(it)) it.asInt else null }
                ?: DEFAULT_TTL_SECONDS.takeIf { !payload.has(KEY_TTL_SECONDS) }
            val issuedAt = payload.get(KEY_ISSUED_AT)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
                ?.asString?.let(::parseInstant)
            val argsReadable = !payload.has(KEY_ARGS) || payload.get(KEY_ARGS).isJsonObject
            val window = ttl?.takeIf { it in MIN_TTL_SECONDS..MAX_TTL_SECONDS }
                ?.takeIf { version == PAYLOAD_VERSION && argsReadable }
            return if (verb != null && issuedAt != null && window != null) {
                RemoteCommandRequest(requestId, controllerId, verb, args, issuedAt, window, transport)
            } else {
                null
            }
        }

        /** The answer of REMOTE-CONTROL rule 5; one whose `data` would pass the bound goes without it. */
        internal fun answerPayload(answer: RemoteCommandAnswer): JsonObject {
            val full = payload(answer, answer.data, truncated = false)
            return if (E2eBytes.utf8(full.toString()).size <= MAX_PAYLOAD_BYTES) {
                full
            } else {
                payload(answer, null, truncated = true)
            }
        }

        private fun payload(answer: RemoteCommandAnswer, data: JsonObject?, truncated: Boolean) = JsonObject().apply {
            addProperty(KEY_VERSION, PAYLOAD_VERSION)
            addProperty("status", answer.status)
            addProperty("exit", answer.exit)
            answer.reason?.let { addProperty("reason", it) }
            addProperty("message", answer.message)
            data?.let { add("data", it) }
            addProperty("truncated", truncated)
        }

        private fun isWholeNumber(value: JsonElement): Boolean =
            value.isJsonPrimitive && value.asJsonPrimitive.isNumber &&
                value.asDouble.let { it == Math.floor(it) && it in Int.MIN_VALUE.toDouble()..Int.MAX_VALUE.toDouble() }

        private fun parseInstant(text: String): Long? = try {
            Instant.parse(text).toEpochMilli()
        } catch (e: DateTimeParseException) {
            null
        }
    }
}
