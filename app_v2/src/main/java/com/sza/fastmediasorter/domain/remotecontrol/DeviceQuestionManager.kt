package com.sza.fastmediasorter.domain.remotecontrol

import com.google.gson.JsonObject
import com.sza.fastmediasorter.core.di.ApplicationScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.IOException
import java.time.Instant
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The pending slots of `device ask` (REMOTE-CONTROL rules 12 and 30). A question is admitted on its ordinary turn
 * and waits here, so the serial queue goes on. Tap, dismissal, deadline, withdrawal and lost access all race for
 * one terminal answer; the first to mark the slot finished wins, and the answer reaches the replay ring before the
 * slot is released, so a repeated delivery finds either the slot or the ring.
 */
@Singleton
class DeviceQuestionManager internal constructor(
    private val remoteControl: RemoteControlRepository,
    private val questions: DeviceQuestionRepository,
    private val presenter: DeviceQuestionPresenter,
    private val scope: CoroutineScope,
    private val now: () -> Long,
) {
    @Inject
    constructor(
        remoteControl: RemoteControlRepository,
        questions: DeviceQuestionRepository,
        presenter: DeviceQuestionPresenter,
        @ApplicationScope scope: CoroutineScope,
    ) : this(remoteControl, questions, presenter, scope, System::currentTimeMillis)

    private class Slot(
        val question: DeviceQuestion,
        val request: RemoteCommandRequest,
        val access: RemoteAccessCheck,
        val outcome: CompletableDeferred<RemoteCommandAnswer> = CompletableDeferred(),
    ) {
        var finished = false
        var deadline: Job? = null
    }

    private val lock = Mutex()
    private val slots = LinkedHashMap<String, Slot>()
    private var watcher: Job? = null

    fun canShow(): Boolean = presenter.canShow()

    suspend fun admit(
        request: RemoteCommandRequest,
        grant: RemoteControllerGrant,
        args: DeviceQuestionArguments,
        access: RemoteAccessCheck,
    ): RemoteAdmission {
        val admission = lock.withLock {
            val same = slots.values.firstOrNull {
                it.request.controllerKey == request.controllerKey && it.request.requestId == request.requestId
            }
            when {
                same != null -> RemoteAdmission.Later(same.outcome)
                else -> remoteControl.findAnswered(request.fromDeviceId, request.requestId)
                    ?.let { RemoteAdmission.Later(CompletableDeferred(it)) }
                    ?: open(request, grant, args, access)
            }
        }
        if (admission is RemoteAdmission.Now && admission.answer.reason == REASON_NO_REPLY) {
            Timber.i("DeviceQuestionManager: question not shown, notifications are off")
        }
        return admission
    }

    /** `device ask-cancel`: only the controller that asked withdraws its own question. */
    suspend fun withdraw(controller: RemoteControllerKey, questionId: String): Boolean {
        val token = lock.withLock {
            slots.values.firstOrNull {
                !it.finished && it.request.controllerKey == controller && it.question.questionId == questionId
            }?.question?.token
        }
        return token != null && finish(token, DeviceQuestionOutcome.WITHDRAWN, null)
    }

    /** A tap on option [index]; [deviceLocked] is the keyguard state when the tap arrived. */
    suspend fun choose(token: String, index: Int, deviceLocked: Boolean): DeviceQuestionChoice {
        val slot = lock.withLock { slots[token]?.takeIf { !it.finished } }
        val choice = when {
            slot == null || index !in slot.question.options.indices -> DeviceQuestionChoice.GONE
            deviceLocked && !questions.allowLockScreen.first() -> DeviceQuestionChoice.NEEDS_UNLOCK
            !slot.access.permitted() -> DeviceQuestionChoice.NOT_PERMITTED
            else -> DeviceQuestionChoice.ACCEPTED
        }
        when (choice) {
            DeviceQuestionChoice.ACCEPTED -> finish(token, DeviceQuestionOutcome.ANSWERED, index)
            DeviceQuestionChoice.NOT_PERMITTED -> finish(token, DeviceQuestionOutcome.NOT_PERMITTED, null)
            else -> Unit
        }
        return choice
    }

    /** The person swiped the notification away: the asker learns `no-reply`. */
    suspend fun dismiss(token: String) {
        finish(token, DeviceQuestionOutcome.NO_REPLY, null)
    }

    private suspend fun open(
        request: RemoteCommandRequest,
        grant: RemoteControllerGrant,
        args: DeviceQuestionArguments,
        access: RemoteAccessCheck,
    ): RemoteAdmission {
        val active = slots.values.filterNot { it.finished }
        val taken = active.any {
            it.request.controllerKey == request.controllerKey && it.question.questionId == args.questionId
        }
        if (active.size >= MAX_ACTIVE || taken) return RemoteAdmission.Now(RemoteCommandAnswer.busy())
        return present(request, grant, args, access)
    }

    private suspend fun present(
        request: RemoteCommandRequest,
        grant: RemoteControllerGrant,
        args: DeviceQuestionArguments,
        access: RemoteAccessCheck,
    ): RemoteAdmission {
        val question = DeviceQuestion(
            token = UUID.randomUUID().toString(),
            controllerKey = request.controllerKey,
            requestId = request.requestId,
            questionId = args.questionId,
            senderName = grant.deviceName,
            senderProduct = request.senderProduct,
            question = args.question,
            options = args.options,
        )
        val shown = presenter.canShow() && presenter.show(question, questions.allowLockScreen.first())
        if (!shown) return RemoteAdmission.Now(answerFor(question, DeviceQuestionOutcome.NO_REPLY, null))
        val slot = Slot(question, request, access)
        slots[question.token] = slot
        slot.deadline = scope.launch {
            delay(args.timeoutSeconds * MILLIS_PER_SECOND)
            withContext(NonCancellable) { finish(question.token, DeviceQuestionOutcome.NO_REPLY, null) }
        }
        if (watcher == null) watcher = scope.launch { watch() }
        return RemoteAdmission.Later(slot.outcome)
    }

    // Rule 12: the switch, a grant or the lock-screen toggle moving re-judges every waiting question at once.
    private suspend fun watch() {
        combine(remoteControl.listening, remoteControl.grants, questions.allowLockScreen) { _, _, allow -> allow }
            .collect { allow ->
                val waiting = lock.withLock { slots.values.filterNot { it.finished } }
                waiting.forEach { slot ->
                    if (slot.access.permitted()) {
                        presenter.show(slot.question, allow)
                    } else {
                        finish(slot.question.token, DeviceQuestionOutcome.NOT_PERMITTED, null)
                    }
                }
            }
    }

    private suspend fun finish(token: String, outcome: DeviceQuestionOutcome, index: Int?): Boolean {
        val slot = lock.withLock { slots[token]?.takeIf { !it.finished }?.also { it.finished = true } } ?: return false
        slot.deadline?.cancel()
        presenter.remove(slot.question)
        val answer = answerFor(slot.question, outcome, index)
        val resolvedAt = now()
        record(slot, outcome, index, resolvedAt)
        try {
            remoteControl.recordAnswered(
                slot.request.fromDeviceId,
                slot.request.requestId,
                answer,
                keepUntil(slot.request, resolvedAt),
            )
        } catch (error: IOException) {
            Timber.w(error, "DeviceQuestionManager: final answer not kept in the replay ring")
        }
        lock.withLock {
            slots.remove(token)
            if (slots.isEmpty()) {
                watcher?.cancel()
                watcher = null
            }
        }
        slot.outcome.complete(answer)
        return true
    }

    private suspend fun record(slot: Slot, outcome: DeviceQuestionOutcome, index: Int?, resolvedAt: Long) {
        if (outcome == DeviceQuestionOutcome.NOT_PERMITTED) return
        try {
            questions.append(
                DeviceQuestionRecord(
                    timeMillis = resolvedAt,
                    senderName = slot.question.senderName,
                    senderProduct = slot.question.senderProduct,
                    question = slot.question.question,
                    outcome = outcome,
                    answer = index?.let(slot.question.options::get),
                ),
            )
        } catch (error: IOException) {
            Timber.w(error, "DeviceQuestionManager: history line not written")
        }
    }

    private fun answerFor(question: DeviceQuestion, outcome: DeviceQuestionOutcome, index: Int?): RemoteCommandAnswer {
        val data = JsonObject().apply {
            addProperty(KEY_QUESTION_ID, question.questionId)
            addProperty(KEY_OUTCOME, outcome.wire)
        }
        return when (outcome) {
            DeviceQuestionOutcome.ANSWERED -> RemoteCommandAnswer.done(
                data.apply {
                    val chosen = index ?: 0
                    addProperty(KEY_ANSWER, question.options[chosen])
                    addProperty(KEY_INDEX, chosen)
                    addProperty(KEY_ANSWERED_AT, Instant.ofEpochMilli(now()).toString())
                },
            )
            DeviceQuestionOutcome.NO_REPLY -> RemoteCommandAnswer(
                RemoteCommandAnswer.STATUS_FAILED,
                RemoteCommandAnswer.EXIT_NOT_PROVEN,
                REASON_NO_REPLY,
                "Nobody answered the question.",
                data,
            )
            DeviceQuestionOutcome.WITHDRAWN -> RemoteCommandAnswer(
                RemoteCommandAnswer.STATUS_REFUSED,
                RemoteCommandAnswer.EXIT_STOPPED,
                REASON_ASK_WITHDRAWN,
                "The asking device withdrew the question.",
                data,
            )
            DeviceQuestionOutcome.NOT_PERMITTED -> RemoteCommandAnswer.notPermitted()
        }
    }

    /** Rule 12: a final answer stays replayable until max(issuedAt + ttl, resolvedAt) + 300 s. */
    private fun keepUntil(request: RemoteCommandRequest, resolvedAt: Long): Long =
        maxOf(request.issuedAtMillis + request.ttlSeconds * MILLIS_PER_SECOND, resolvedAt) +
            DecideRemoteCommandUseCase.CLOCK_SKEW_MS

    companion object {
        const val MAX_ACTIVE = 8
        const val REASON_NO_REPLY = "no-reply"
        const val REASON_ASK_WITHDRAWN = "ask-withdrawn"
        const val KEY_QUESTION_ID = "questionId"
        const val KEY_OUTCOME = "outcome"
        const val KEY_ANSWER = "answer"
        const val KEY_INDEX = "index"
        const val KEY_ANSWERED_AT = "answeredAt"
        private const val MILLIS_PER_SECOND = 1_000L
    }
}
