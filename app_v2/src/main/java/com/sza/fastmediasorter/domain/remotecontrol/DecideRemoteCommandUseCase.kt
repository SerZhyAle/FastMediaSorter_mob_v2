package com.sza.fastmediasorter.domain.remotecontrol

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.floor

/** The answer to send, and the work that waits until it is on the wire. */
data class RemoteDecision(
    val answer: RemoteCommandAnswer,
    val replayed: Boolean = false,
    val afterAnswer: (suspend () -> Unit)? = null,
    val logReason: String? = answer.reason,
    /** Non-null for a request that waits off the serial turn; [answer] is then only a placeholder. */
    val pending: (suspend () -> RemoteCommandAnswer)? = null,
)

/**
 * Decides one opened request on this device (REMOTE-CONTROL rules 8 to 13). Requests are handled one at a time
 * in arrival order, so a request queued behind a consent prompt is judged for time when its turn comes.
 * The controller is [RemoteCommandRequest.fromDeviceId] as read from the opened box, never the frame's clear id.
 */
@Singleton
class DecideRemoteCommandUseCase internal constructor(
    private val repository: RemoteControlRepository,
    private val handlers: Set<RemoteVerbHandler>,
    private val prompter: RemoteConsentPrompter,
    private val now: () -> Long,
) {

    @Inject
    constructor(
        repository: RemoteControlRepository,
        handlers: Set<@JvmSuppressWildcards RemoteVerbHandler>,
        prompter: RemoteConsentPrompter,
    ) : this(repository, handlers, prompter, System::currentTimeMillis)

    private val turn = Mutex()

    suspend operator fun invoke(request: RemoteCommandRequest, directory: RemoteControllerDirectory): RemoteDecision =
        if (passesTurn(request)) decide(request, directory) else turn.withLock { decide(request, directory) }

    /** Whether [verb] may be routed around the serial queue before its box is judged (rule 12). */
    fun isOutOfBand(verb: String): Boolean = handlers.any { it.spec.name == verb && it.spec.outOfBand }

    // Rule 12: a withdrawal needing no consent prompt is not held behind another request's prompt.
    private suspend fun passesTurn(request: RemoteCommandRequest): Boolean {
        val handler = if (!isLocalOnlyVerb(request.verb)) {
            handlers.firstOrNull { it.spec.name == request.verb && it.spec.outOfBand }
        } else {
            null
        }
        val grant = handler?.let { currentGrant(request) }
        return handler != null && grant != null && grant.levelFor(handler.spec, allSpecs) == RemoteAccessLevel.ALWAYS
    }

    private suspend fun decide(request: RemoteCommandRequest, directory: RemoteControllerDirectory): RemoteDecision {
        // P11: local-only mode, circle, offered-folder, and secret-read attempts are always refused and logged.
        if (isLocalOnlyVerb(request.verb)) {
            val refused = RemoteDecision(
                answer = RemoteCommandAnswer.unknownVerb(),
                logReason = RemoteCommandLogEntry.REASON_LOCAL_ONLY_REFUSED,
            )
            repository.recordAnswered(request.fromDeviceId, request.requestId, refused.answer, keepUntil(request))
            repository.appendLog(logEntry(request, grant = null, handler = null, refused.answer, refused.logReason))
            return refused
        }
        val grant = currentGrant(request)
        // Rule 20: a verb whose platform permission has not been given is as absent as one never hosted.
        val handler = handlers.firstOrNull { it.spec.name == request.verb && it.available() }
        val refusal = refusal(request, grant, handler, directory)
        val decision = if (refusal != null || grant == null || handler == null) {
            RemoteDecision(refusal ?: RemoteCommandAnswer.notPermitted())
        } else {
            stored(request) ?: answer(request, grant, handler, directory)
        }
        // A waiting request is recorded and logged by its pending half, once the answer is final.
        if (decision.pending == null) {
            if (!decision.replayed) {
                repository.recordAnswered(request.fromDeviceId, request.requestId, decision.answer, keepUntil(request))
            }
            repository.appendLog(logEntry(request, grant, handler, decision.answer, decision.logReason))
        }
        return decision
    }

    /**
     * In `personal` mode, verified current-epoch circle members bypass rules 8-10 via an ephemeral grant
     * (leaving `grants_v3` untouched); rejected circle peers always fail closed; non-circle peers keep
     * strict rules 8-10 without bypassing.
     */
    private suspend fun currentGrant(request: RemoteCommandRequest): RemoteControllerGrant? = when {
        request.personalMode && request.circleRejected -> null
        request.personalMode && request.circleVerified -> personalMemberGrant(request)
        else -> if (repository.listening.first()) {
            repository.grants.first().firstOrNull { it.key == request.controllerKey }
        } else {
            null
        }
    }

    private fun personalMemberGrant(request: RemoteCommandRequest): RemoteControllerGrant = RemoteControllerGrant(
        deviceId = request.fromDeviceId,
        deviceName = request.senderProduct?.takeIf(String::isNotBlank) ?: request.fromDeviceId,
        classes = emptyMap(),
        verbs = emptyMap(),
        transport = request.transport,
        personalCircleMember = true,
    )

    private suspend fun refusal(
        request: RemoteCommandRequest,
        grant: RemoteControllerGrant?,
        handler: RemoteVerbHandler?,
        directory: RemoteControllerDirectory,
    ): RemoteCommandAnswer? = when {
        grant == null -> RemoteCommandAnswer.notPermitted()
        else -> membershipRefusal(request, grant, directory) ?: verbRefusal(request, grant, handler)
    }

    /** A controller revoked from the account loses its grants here, without the person touching the target (R10). */
    private suspend fun membershipRefusal(
        request: RemoteCommandRequest,
        grant: RemoteControllerGrant,
        directory: RemoteControllerDirectory,
    ): RemoteCommandAnswer? = when (directory.membership(grant.deviceId)) {
        RemoteControllerMembership.PRESENT -> null
        RemoteControllerMembership.ABSENT -> {
            // Preserve strict grants_v3 untouched while in personal mode (REMOTE-CONTROL 0.29 rule 35).
            if (!request.personalMode) {
                repository.revoke(grant.deviceId, grant.transport)
            }
            RemoteCommandAnswer.notPermitted()
        }
        RemoteControllerMembership.UNKNOWN -> RemoteCommandAnswer.busy()
    }

    private val allSpecs: List<RemoteVerbSpec> by lazy { handlers.map(RemoteVerbHandler::spec) }

    private fun verbRefusal(
        request: RemoteCommandRequest,
        grant: RemoteControllerGrant,
        handler: RemoteVerbHandler?,
    ): RemoteCommandAnswer? = when {
        handler == null -> RemoteCommandAnswer.unknownVerb()
        grant.levelFor(handler.spec, allSpecs) == RemoteAccessLevel.NO_ACCESS -> RemoteCommandAnswer.notPermitted()
        isExpired(request) -> RemoteCommandAnswer.expired()
        else -> null
    }

    private suspend fun stored(request: RemoteCommandRequest): RemoteDecision? =
        repository.findAnswered(request.fromDeviceId, request.requestId)?.let { RemoteDecision(it, replayed = true) }

    private suspend fun answer(
        request: RemoteCommandRequest,
        grant: RemoteControllerGrant,
        handler: RemoteVerbHandler,
        directory: RemoteControllerDirectory,
    ): RemoteDecision {
        // P9: verified personal-mode circle members run confirm: device verbs without target prompts.
        val asks = !grant.personalCircleMember && (
            grant.levelFor(handler.spec, allSpecs) != RemoteAccessLevel.ALWAYS ||
                handler.spec.confirm == RemoteConfirm.DEVICE
            )
        return when {
            !argumentsValid(handler.spec.args, request.args) -> RemoteDecision(RemoteCommandAnswer.badArgument())
            !asks -> execute(handler, request, grant, directory)
            else -> when (prompter.askOutcome(grant.deviceName, handler, request.args)) {
                RemoteConsentOutcome.ACCEPTED -> execute(handler, request, grant, directory).also { prompter.ran() }
                RemoteConsentOutcome.DECLINED -> RemoteDecision(RemoteCommandAnswer.declined())
                RemoteConsentOutcome.NOT_SHOWN -> RemoteDecision(
                    RemoteCommandAnswer.declined(),
                    logReason = RemoteCommandLogEntry.REASON_PROMPT_NOT_SHOWN,
                )
            }
        }
    }

    // A verb that throws must still be answered and logged; the queue serves the next request either way.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun execute(
        handler: RemoteVerbHandler,
        request: RemoteCommandRequest,
        grant: RemoteControllerGrant,
        directory: RemoteControllerDirectory,
    ): RemoteDecision {
        val access = RemoteAccessCheck { stillPermitted(request, handler, directory) }
        val admission = try {
            handler.admit(request, grant, access)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Timber.w(error, "Remote verb %s was not admitted", handler.spec.name)
            RemoteAdmission.Now(failedOnTarget())
        }
        return when (admission) {
            null -> run(handler, request.args, grant)
            is RemoteAdmission.Now -> RemoteDecision(admission.answer)
            is RemoteAdmission.Later -> waiting(request, grant, handler, admission)
        }
    }

    private fun waiting(
        request: RemoteCommandRequest,
        grant: RemoteControllerGrant,
        handler: RemoteVerbHandler,
        admission: RemoteAdmission.Later,
    ) = RemoteDecision(
        answer = RemoteCommandAnswer(RemoteCommandAnswer.STATUS_ACCEPTED, RemoteCommandAnswer.EXIT_OK),
        pending = {
            val answer = admission.outcome.await()
            repository.appendLog(logEntry(request, grant, handler, answer, answer.reason))
            answer
        },
    )

    /** Rule 12 during a wait: switch on, the command still above `no-access`, the key still the pinned one. */
    private suspend fun stillPermitted(
        request: RemoteCommandRequest,
        handler: RemoteVerbHandler,
        directory: RemoteControllerDirectory,
    ): Boolean {
        val grant = currentGrant(request)
        return grant != null && grant.levelFor(handler.spec, allSpecs) != RemoteAccessLevel.NO_ACCESS &&
            directory.membership(grant.deviceId) == RemoteControllerMembership.PRESENT
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun run(
        handler: RemoteVerbHandler,
        args: JsonObject,
        grant: RemoteControllerGrant,
    ): RemoteDecision {
        val answer = try {
            handler.run(args, grant)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Timber.w(error, "Remote verb %s failed", handler.spec.name)
            failedOnTarget()
        }
        return RemoteDecision(answer, afterAnswer = { handler.afterAnswer(answer) })
    }

    private fun failedOnTarget() = RemoteCommandAnswer(
        RemoteCommandAnswer.STATUS_FAILED,
        RemoteCommandAnswer.EXIT_FAILED,
        message = "The verb failed on the target.",
    )

    private fun isExpired(request: RemoteCommandRequest): Boolean {
        val clock = now()
        return keepUntil(request) < clock || request.issuedAtMillis > clock + CLOCK_SKEW_MS
    }

    /** The ring keeps an answer exactly as long as the time check would still let the box through (rule 12). */
    private fun keepUntil(request: RemoteCommandRequest): Long =
        request.issuedAtMillis + request.ttlSeconds * MILLIS_PER_SECOND + CLOCK_SKEW_MS

    private fun logEntry(
        request: RemoteCommandRequest,
        grant: RemoteControllerGrant?,
        handler: RemoteVerbHandler?,
        answer: RemoteCommandAnswer,
        logReason: String?,
    ) = RemoteCommandLogEntry(
        timeMillis = now(),
        controllerName = grant?.deviceName,
        deviceId = request.fromDeviceId,
        verified = true,
        verb = request.verb.take(MAX_LOGGED_VERB_LENGTH),
        riskClass = handler?.spec?.riskClass,
        status = answer.status,
        reason = logReason,
    )

    companion object {
        const val CLOCK_SKEW_MS = 300_000L
        private const val MILLIS_PER_SECOND = 1_000L
        private const val MAX_LOGGED_VERB_LENGTH = 64
        private val WHITESPACE = Regex("\\s+")
        private val LOCAL_ONLY_PREFIXES = listOf(
            "exchange mode",
            "exchange link",
            "exchange device-remove",
            "exchange devices",
            "setup ",
            "access-mode",
            "circle ",
            "circle-",
            "offered ",
            "offered-",
        )
        private val LOCAL_ONLY_EXACT = setOf("setup", "offered", "access-mode", "circle")
        private val SECRET_TOKENS = listOf(
            "circlesecret",
            "circle-secret",
            "circle_secret",
            "linksecret",
            "link-secret",
        )

        /** Defense-in-depth guard for P11 local-only boundaries (REMOTE-CONTROL 0.29 rules 32 and 36). */
        internal fun isLocalOnlyVerb(verb: String): Boolean {
            val normalized = verb.trim().lowercase(Locale.ROOT).replace(WHITESPACE, " ")
            if (normalized.isEmpty()) return false
            return normalized in LOCAL_ONLY_EXACT ||
                LOCAL_ONLY_PREFIXES.any(normalized::startsWith) ||
                SECRET_TOKENS.any(normalized::contains)
        }

        /** Unknown members, a wrong kind, an enum value outside its list and a missing required member all fail. */
        internal fun argumentsValid(declared: List<RemoteVerbArg>, args: JsonObject): Boolean {
            val byName = declared.associateBy { it.name }
            val known = args.keySet().all { name -> byName[name]?.let { accepts(it, args.get(name)) } == true }
            return known && declared.filter { it.required }.all { args.has(it.name) }
        }

        private fun accepts(arg: RemoteVerbArg, value: JsonElement): Boolean = if (arg.kind == RemoteArgKind.ARRAY) {
            value.isJsonArray && value.asJsonArray.all { element ->
                arg.items?.let { item -> acceptsScalar(arg.copy(kind = item, items = null), element) } == true
            }
        } else {
            acceptsScalar(arg, value)
        }

        private fun acceptsScalar(arg: RemoteVerbArg, value: JsonElement): Boolean {
            val primitive = value.takeIf { it.isJsonPrimitive }?.asJsonPrimitive ?: return false
            return when (arg.kind) {
                RemoteArgKind.STRING -> primitive.isString
                RemoteArgKind.INT -> primitive.isNumber && primitive.asDouble.let { it == floor(it) }
                RemoteArgKind.BOOL -> primitive.isBoolean
                RemoteArgKind.ENUM -> primitive.isString && primitive.asString in arg.values
                RemoteArgKind.ARRAY -> false
            }
        }
    }
}
