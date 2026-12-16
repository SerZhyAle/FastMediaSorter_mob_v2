package com.sza.fastmediasorter.worker

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.sza.fastmediasorter.domain.usecase.ticket.DeliverQueuedTicketsUseCase
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import java.util.concurrent.TimeUnit

/**
 * S4554 / S5555: delivers the phone's ticket outbox and polls for PC verdicts on a bounded schedule.
 *
 * A user action (new packet, "Check status", Drive grant) runs an immediate pass, then schedules
 * bounded follow-up passes capped at 5 minutes while packets await upload or a PC verdict.
 */
@HiltWorker
class TicketInboxDeliveryWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val deliver: DeliverQueuedTicketsUseCase
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val report = deliver()
        val retryable = (report.waiting - report.blocked).coerceAtLeast(0)
        val awaitingVerdict = report.awaitingVerdict
        val isImmediate = inputData.getBoolean(KEY_IMMEDIATE, false)
        if (retryable == 0 && awaitingVerdict == 0) {
            if (isImmediate) {
                WorkManager.getInstance(applicationContext).cancelUniqueWork(BACKOFF_WORK_NAME)
            }
            return Result.success()
        }
        val nextStep = if (isImmediate || report.delivered > 0) {
            0
        } else {
            (inputData.getInt(KEY_STEP, 0) + 1).coerceAtMost(MAX_SCHEDULE_STEP)
        }
        val delaySeconds = nextDelaySeconds(nextStep, awaitingVerdict > 0, retryable > 0)
        val policy = if (isImmediate) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.APPEND_OR_REPLACE
        enqueueFollowUp(applicationContext, nextStep, delaySeconds, policy)
        return Result.success()
    }

    companion object {
        private const val BACKOFF_WORK_NAME = "ticket_inbox_delivery"
        private const val IMMEDIATE_WORK_NAME = "ticket_inbox_delivery_now"
        private const val KEY_IMMEDIATE = "immediate"
        private const val KEY_STEP = "step"
        private val VERDICT_DELAYS_SECONDS = longArrayOf(10L, 15L, 20L, 30L, 60L, 120L, 300L)
        private val RETRY_DELAYS_SECONDS = longArrayOf(15L, 30L, 60L, 120L, 300L)
        private val MAX_SCHEDULE_STEP = maxOf(VERDICT_DELAYS_SECONDS.lastIndex, RETRY_DELAYS_SECONDS.lastIndex)

        internal fun nextDelaySeconds(
            step: Int,
            hasAwaitingVerdict: Boolean,
            hasRetryableWaiting: Boolean,
        ): Long = when {
            hasAwaitingVerdict && hasRetryableWaiting -> minOf(
                VERDICT_DELAYS_SECONDS[step.coerceIn(0, VERDICT_DELAYS_SECONDS.lastIndex)],
                RETRY_DELAYS_SECONDS[step.coerceIn(0, RETRY_DELAYS_SECONDS.lastIndex)],
            )
            hasAwaitingVerdict -> VERDICT_DELAYS_SECONDS[step.coerceIn(0, VERDICT_DELAYS_SECONDS.lastIndex)]
            else -> RETRY_DELAYS_SECONDS[step.coerceIn(0, RETRY_DELAYS_SECONDS.lastIndex)]
        }

        /** A pass on the next connectivity, started by a user action. */
        fun enqueue(context: Context) {
            val request = OneTimeWorkRequestBuilder<TicketInboxDeliveryWorker>()
                .setConstraints(networkConstraint())
                .setInputData(workDataOf(KEY_IMMEDIATE to true))
                .build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork(IMMEDIATE_WORK_NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
        }

        // APPEND_OR_REPLACE when called from inside BACKOFF_WORK_NAME keeps the running work from cancelling itself.
        private fun enqueueFollowUp(
            context: Context,
            step: Int,
            delaySeconds: Long,
            policy: ExistingWorkPolicy,
        ) {
            val request = OneTimeWorkRequestBuilder<TicketInboxDeliveryWorker>()
                .setConstraints(networkConstraint())
                .setInitialDelay(delaySeconds, TimeUnit.SECONDS)
                .setInputData(workDataOf(KEY_STEP to step))
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(BACKOFF_WORK_NAME, policy, request)
        }

        private fun networkConstraint(): Constraints =
            Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
    }
}
