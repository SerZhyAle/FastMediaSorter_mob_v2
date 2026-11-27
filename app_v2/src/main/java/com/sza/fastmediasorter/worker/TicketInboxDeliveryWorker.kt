package com.sza.fastmediasorter.worker

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.BackoffPolicy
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
import timber.log.Timber
import java.util.concurrent.TimeUnit

/**
 * S4554: delivers the phone's ticket outbox into the Drive inbox once the network is up.
 *
 * A packet filed offline is complete on disk already, so this work only uploads and reads back.
 *
 * Two unique works share this class. A user action (a new packet, "Check status", a Drive grant) runs an
 * immediate pass that never retries, so a later action appended behind it waits only for a running pass and
 * never for a backoff that WorkManager may stretch to 5 h. A pass that leaves packets a retry could still
 * deliver keeps the backoff chain alive; packets that wait for the user do not count, so they never set
 * the retry pace. Neither chain replaces running work, so no upload is cancelled half-way.
 */
@HiltWorker
class TicketInboxDeliveryWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val deliver: DeliverQueuedTicketsUseCase
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val report = deliver()
        val retryable = report.waiting - report.blocked
        Timber.d("S4909: pass immediate=${inputData.getBoolean(KEY_IMMEDIATE, false)} report=$report")
        if (inputData.getBoolean(KEY_IMMEDIATE, false)) {
            if (retryable > 0) enqueueBackoff(applicationContext)
            return Result.success()
        }
        return if (retryable > 0 && runAttemptCount < MAX_ATTEMPTS) Result.retry() else Result.success()
    }

    companion object {
        private const val BACKOFF_WORK_NAME = "ticket_inbox_delivery"
        private const val IMMEDIATE_WORK_NAME = "ticket_inbox_delivery_now"
        private const val KEY_IMMEDIATE = "immediate"
        private const val MAX_ATTEMPTS = 20
        private const val BACKOFF_SECONDS = 60L

        /** A pass on the next connectivity, started by a user action. */
        fun enqueue(context: Context) {
            val request = OneTimeWorkRequestBuilder<TicketInboxDeliveryWorker>()
                .setConstraints(networkConstraint())
                .setInputData(workDataOf(KEY_IMMEDIATE to true))
                .build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork(IMMEDIATE_WORK_NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
        }

        // KEEP: a chain already backing off keeps its pace; the immediate pass covers the user's urgency.
        private fun enqueueBackoff(context: Context) {
            val request = OneTimeWorkRequestBuilder<TicketInboxDeliveryWorker>()
                .setConstraints(networkConstraint())
                .setInitialDelay(BACKOFF_SECONDS, TimeUnit.SECONDS)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_SECONDS, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(BACKOFF_WORK_NAME, ExistingWorkPolicy.KEEP, request)
        }

        private fun networkConstraint(): Constraints =
            Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
    }
}
