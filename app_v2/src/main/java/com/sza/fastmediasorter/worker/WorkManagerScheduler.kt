package com.sza.fastmediasorter.worker

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.sza.fastmediasorter.core.util.rethrowIfCancellation
import com.sza.fastmediasorter.domain.model.ScheduledOperation
import com.sza.fastmediasorter.domain.model.computeNextRunAt
import com.sza.fastmediasorter.domain.model.realignedToClock
import com.sza.fastmediasorter.domain.repository.ScheduledOperationRepository
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Manager for scheduling and managing WorkManager tasks.
 * Handles periodic trash cleanup, background resource sync,
 * and one-time scheduled file operations.
 */
@Singleton
class WorkManagerScheduler @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val scheduledOperationRepository: ScheduledOperationRepository,
    private val settingsRepository: SettingsRepository,
    private val scheduledSlotZoneManager: ScheduledSlotZoneManager,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val followingSwitch = AtomicBoolean(false)

    companion object {
        // Shared tag carried by EVERY scheduled-operation work request. Bulk cancellation goes
        // through cancelAllWorkByTag, which matches an exact tag - the per-operation unique names
        // (sched_op_<id> / sched_op_run_all) cannot be cancelled as a group, so a single common tag
        // is the only handle that reaches all of them at once.
        //
        // S1421: for the same reason it is also the only handle that can *observe* the family, so the
        // launcher status strip reads it. Visible outside this class since then.
        const val TAG_SCHEDULED_OP = "sched_op"
    }

    /**
     * Schedule periodic trash cleanup worker
     * Runs every 15 minutes to clean up trash folders older than 5 minutes
     * First run delayed by 1 minute to avoid blocking app startup
     */
    fun scheduleTrashCleanup() {
        try {
            // S2536: this is the most frequent periodic schedule in the app at every 15 minutes, and
            // it was one of two here that carried no battery constraint. Deleting an expired trash
            // folder is work that can wait for a charge.
            val constraints = Constraints.Builder()
                .setRequiresBatteryNotLow(true)
                .build()

            val workRequest = PeriodicWorkRequestBuilder<TrashCleanupWorker>(
                repeatInterval = 15,
                repeatIntervalTimeUnit = TimeUnit.MINUTES
            )
                .setConstraints(constraints)
                .setInitialDelay(1, TimeUnit.MINUTES) // Delay first run to reduce startup load
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()

            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                TrashCleanupWorker.WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP, // Keep existing if already scheduled
                workRequest
            )

            Timber.i("WorkManagerScheduler: Scheduled periodic trash cleanup (every 15 minutes, first run in 1 minute)")
        } catch (e: Exception) {
            Timber.e(e, "WorkManagerScheduler: Failed to schedule trash cleanup")
        }
    }

    /**
     * Cancel trash cleanup worker
     */
    fun cancelTrashCleanup() {
        try {
            WorkManager.getInstance(context).cancelUniqueWork(TrashCleanupWorker.WORK_NAME)
            Timber.i("WorkManagerScheduler: Cancelled trash cleanup worker")
        } catch (e: Exception) {
            Timber.e(e, "WorkManagerScheduler: Failed to cancel trash cleanup")
        }
    }

    /**
     * Schedule periodic background sync for all resources (local + network).
     * Network constraint is NOT required so local directories sync even offline.
     * Network resources are scanned when connectivity is available; failures are non-fatal.
     *
     * @param intervalHours How often to sync (minimum 1 hour enforced by WorkManager).
     */
    fun scheduleResourcesSync(intervalHours: Long) {
        try {
            val effectiveInterval = intervalHours.coerceAtLeast(1L)
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.NOT_REQUIRED) // local sync must work offline
                .setRequiresBatteryNotLow(true)
                .build()

            val workRequest = PeriodicWorkRequestBuilder<NetworkFilesSyncWorker>(
                effectiveInterval, TimeUnit.HOURS
            )
                .setConstraints(constraints)
                .setInitialDelay(5, TimeUnit.MINUTES)
                .addTag(NetworkFilesSyncWorker.WORK_NAME)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()

            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                NetworkFilesSyncWorker.WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                workRequest
            )
            Timber.i("WorkManagerScheduler: Resource sync scheduled every $effectiveInterval h")
        } catch (e: Exception) {
            Timber.e(e, "WorkManagerScheduler: Failed to schedule resource sync")
        }
    }

    /**
     * Cancel the periodic background resource sync worker.
     */
    fun cancelResourcesSync() {
        try {
            WorkManager.getInstance(context).cancelUniqueWork(NetworkFilesSyncWorker.WORK_NAME)
            Timber.i("WorkManagerScheduler: Resource sync worker cancelled")
        } catch (e: Exception) {
            Timber.e(e, "WorkManagerScheduler: Failed to cancel resource sync")
        }
    }

    /**
     * Schedule periodic orphan cleanup worker.
     * Runs once per day to remove cached file lists that reference deleted resources,
     * and to audit credentials that have no associated resource.
     */
    fun scheduleOrphanCleanup() {
        try {
            // S2536: a daily audit of cached lists and orphaned credentials is the clearest case of
            // work that can wait for a charge - it was the second schedule here with no constraint.
            val constraints = Constraints.Builder()
                .setRequiresBatteryNotLow(true)
                .build()

            val workRequest = PeriodicWorkRequestBuilder<OrphanCleanupWorker>(
                repeatInterval = 24,
                repeatIntervalTimeUnit = TimeUnit.HOURS
            )
                .setConstraints(constraints)
                .setInitialDelay(10, TimeUnit.MINUTES)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()

            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                OrphanCleanupWorker.WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                workRequest
            )
            Timber.i("WorkManagerScheduler: Orphan cleanup scheduled (every 24 h, first run in 10 min)")
        } catch (e: Exception) {
            Timber.e(e, "WorkManagerScheduler: Failed to schedule orphan cleanup")
        }
    }

    /**
     * Schedule periodic worker to retry OAuth token revocations that failed at sign-out time (B5-T3).
     * Requires network. Runs every 6 hours; first attempt delayed 2 minutes after app launch.
     */
    // -------------------------------------------------------------------------
    // Scheduled file operations (OneTimeWork + self-rescheduling)
    // -------------------------------------------------------------------------

    /**
     * Schedule a one-time run of [operation] at [operation.nextRunAt].
     * If nextRunAt is in the past (an overdue slot), runs immediately. If it is null - a schedule that
     * was just restored or imported - the slot is taken from the schedule's own grid and stored, so a
     * restore no longer fires every schedule at once.
     */
    fun scheduleOperation(operation: ScheduledOperation) {
        if (!operation.isEnabled) {
            cancelOperation(operation.id)
            return
        }
        try {
            val now = System.currentTimeMillis()
            val slot = operation.nextRunAt ?: computeNextRunAt(
                operation.startTimeHour,
                operation.startTimeMinute,
                operation.intervalHours,
                operation.intervalMinutes,
                now,
            ).also { persistInitialSlot(operation.id, it) }
            val delayMs = (slot - now).coerceAtLeast(0L)
            val inputData = Data.Builder()
                .putLong(ScheduledOperationsWorker.KEY_OPERATION_ID, operation.id)
                .build()
            val request = OneTimeWorkRequestBuilder<ScheduledOperationsWorker>()
                .setInputData(inputData)
                .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
                // S4232: any live network, never UNMETERED - the owner allows mobile data for a
                // scheduled run and the user carries the responsibility, so WorkManager defers the
                // slot to the first moment a network exists instead of firing into a dead one.
                .setConstraints(
                    Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
                )
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .addTag("sched_op_${operation.id}")
                .addTag(TAG_SCHEDULED_OP)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                "sched_op_${operation.id}",
                ExistingWorkPolicy.REPLACE,
                request
            )
            Timber.i("WorkManagerScheduler: scheduled op=${operation.id} in ${delayMs / 1000}s")
            observeAndReschedule(request.id, operation.id)
        } catch (e: Exception) {
            Timber.e(e, "WorkManagerScheduler: failed to schedule op=${operation.id}")
        }
    }

    /**
     * Run [operationId] immediately regardless of its next scheduled time.
     * Used by the "Run now" button in the UI.
     */
    fun runNow(operationId: Long) {
        try {
            val inputData = Data.Builder()
                .putLong(ScheduledOperationsWorker.KEY_OPERATION_ID, operationId)
                .build()
            val request = OneTimeWorkRequestBuilder<ScheduledOperationsWorker>()
                .setInputData(inputData)
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .addTag("sched_op_$operationId")
                .addTag(TAG_SCHEDULED_OP)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                "sched_op_$operationId",
                ExistingWorkPolicy.REPLACE,
                request
            )
            Timber.i("WorkManagerScheduler: runNow op=$operationId")
            observeAndReschedule(request.id, operationId)
        } catch (e: Exception) {
            Timber.e(e, "WorkManagerScheduler: failed to runNow op=$operationId")
        }
    }

    /** Cancel a specific scheduled operation worker. */
    fun cancelOperation(operationId: Long) {
        try {
            WorkManager.getInstance(context).cancelUniqueWork("sched_op_$operationId")
            Timber.i("WorkManagerScheduler: cancelled op=$operationId")
        } catch (e: Exception) {
            Timber.e(e, "WorkManagerScheduler: failed to cancel op=$operationId")
        }
    }

    /** Cancel ALL scheduled operation workers (e.g. when the user clears the table). */
    fun cancelAllScheduledOperations() {
        try {
            WorkManager.getInstance(context).cancelAllWorkByTag(TAG_SCHEDULED_OP)
            Timber.i("WorkManagerScheduler: cancelled all scheduled operations")
        } catch (e: Exception) {
            Timber.e(e, "WorkManagerScheduler: failed to cancel all scheduled ops")
        }
    }

    /**
     * Re-schedule all enabled operations from the DB.
     * Called on BOOT_COMPLETED, on app start if the feature is enabled, and after a device clock change.
     *
     * Each stored slot is first checked against the clock, because the process may have missed the
     * change (a force-stopped app receives no broadcast).
     *
     * @param keepRunning leaves a running operation alone: replacing its work would cancel it
     *   mid-transfer, and its own finish queues the next slot.
     */
    suspend fun rescheduleAll(keepRunning: Boolean = false) {
        try {
            scheduledSlotZoneManager.moveSlotsToCurrentZone()
            val ops = scheduledOperationRepository.getAllEnabled()
            val now = System.currentTimeMillis()
            ops.forEach { stored ->
                if (keepRunning && isOperationRunning(stored.id)) return@forEach
                val aligned = stored.realignedToClock(now)
                if (aligned != stored) scheduledOperationRepository.update(aligned)
                scheduleOperation(aligned)
            }
            Timber.i("WorkManagerScheduler: rescheduled ${ops.size} scheduled operations")
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Timber.e(e, "WorkManagerScheduler: rescheduleAll failed")
        }
    }

    private suspend fun isOperationRunning(operationId: Long): Boolean =
        WorkManager.getInstance(context)
            .getWorkInfosForUniqueWorkFlow("sched_op_$operationId")
            .first()
            .any { it.state == WorkInfo.State.RUNNING }

    /**
     * Run every enabled operation once, as a single serialized WorkManager chain so at most one
     * operation runs at a time (no parallel foreground services). Skipped while the scheduler is
     * paused. The timed schedule continues independently of this manual burst.
     */
    suspend fun runAllNow() {
        try {
            if (settingsRepository.getSettings().first().scheduledOperationsPaused) {
                Timber.i("WorkManagerScheduler: runAllNow skipped - scheduler paused")
                return
            }
            val ops = scheduledOperationRepository.getAllEnabled()
            if (ops.isEmpty()) {
                Timber.i("WorkManagerScheduler: runAllNow - no enabled operations")
                return
            }
            val requests = ops.map { op ->
                OneTimeWorkRequestBuilder<ScheduledOperationsWorker>()
                    .setInputData(Data.Builder().putLong(ScheduledOperationsWorker.KEY_OPERATION_ID, op.id).build())
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                    .addTag("sched_op_run_all")
                    .addTag(TAG_SCHEDULED_OP)
                    .build()
            }
            var continuation = WorkManager.getInstance(context)
                .beginUniqueWork("sched_op_run_all", ExistingWorkPolicy.REPLACE, requests.first())
            for (r in requests.drop(1)) { continuation = continuation.then(r) }
            continuation.enqueue()
            Timber.i("WorkManagerScheduler: runAllNow enqueued ${requests.size} serialized op(s)")
            com.sza.fastmediasorter.widget.ScheduledTasksWidgetRefresher.refresh(context)
        } catch (e: Exception) {
            Timber.e(e, "WorkManagerScheduler: runAllNow failed")
        }
    }

    /** Durably pause the scheduler: persist the paused flag and cancel all scheduled workers. */
    suspend fun pauseAll() {
        try {
            settingsRepository.updateScheduledOperationsPaused(true)
            cancelAllScheduledOperations()
            Timber.i("WorkManagerScheduler: pauseAll - scheduler paused, workers cancelled")
            com.sza.fastmediasorter.widget.ScheduledTasksWidgetRefresher.refresh(context)
        } catch (e: Exception) {
            Timber.e(e, "WorkManagerScheduler: pauseAll failed")
        }
    }

    /** Durably resume the scheduler: clear the paused flag and reschedule all enabled operations. */
    suspend fun resumeAll() {
        try {
            settingsRepository.updateScheduledOperationsPaused(false)
            rescheduleAll()
            Timber.i("WorkManagerScheduler: resumeAll - scheduler resumed, operations rescheduled")
            com.sza.fastmediasorter.widget.ScheduledTasksWidgetRefresher.refresh(context)
        } catch (e: Exception) {
            Timber.e(e, "WorkManagerScheduler: resumeAll failed")
        }
    }

    /**
     * [scheduleOperation] unless the scheduler is paused. A pause keeps every enabled row stored but
     * leaves nothing queued, and Resume all queues the rows again, so every path that enqueues on its
     * own (an edit, a card toggle, the chain continuing after a finished run) goes through here.
     */
    suspend fun scheduleOperationUnlessPaused(operation: ScheduledOperation) {
        if (settingsRepository.getSettings().first().scheduledOperationsPaused) {
            Timber.i("WorkManagerScheduler: paused - op=${operation.id} not queued")
            return
        }
        scheduleOperation(operation)
    }

    /**
     * Makes the program off-switch and the Pause state take effect whoever writes them - the settings
     * card, the program screen, its Pause button, the program registry, a preset, "enable all" or a
     * restore. The side effect used to live in one ViewModel (and the widget), so every other writer
     * left the enqueued workers running. The first value is skipped: the startup path already
     * reschedules for the stored state. Idempotent, and the explicit [pauseAll] / [resumeAll] it
     * overlaps with converge on the same end state.
     */
    fun startFollowingScheduledOperationsSwitch() {
        if (!followingSwitch.compareAndSet(false, true)) return
        scope.launch {
            settingsRepository.getSettings()
                .map { it.enableScheduledOperations to it.scheduledOperationsPaused }
                .distinctUntilChanged()
                .drop(1)
                .collect { (enabled, paused) ->
                    when {
                        !enabled || paused -> cancelAllScheduledOperations()
                        else -> rescheduleAll()
                    }
                    com.sza.fastmediasorter.widget.ScheduledTasksWidgetRefresher.refresh(context)
                }
        }
    }

    // -------------------------------------------------------------------------
    // X.1: Duplicate detection scan (one-time)
    // -------------------------------------------------------------------------

    fun enqueueDuplicateScan(resourceIds: List<Long>) {
        try {
            val inputData = androidx.work.Data.Builder()
                .putLongArray(DuplicateDetectionWorker.KEY_RESOURCE_IDS, resourceIds.toLongArray())
                .build()
            val request = OneTimeWorkRequestBuilder<DuplicateDetectionWorker>()
                .setInputData(inputData)
                .addTag("duplicate_scan")
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                DuplicateDetectionWorker.UNIQUE_WORK_NAME,
                ExistingWorkPolicy.REPLACE,
                request
            )
            Timber.i("WorkManagerScheduler: duplicate scan enqueued for ${resourceIds.size} resource(s)")
        } catch (e: Exception) {
            Timber.e(e, "WorkManagerScheduler: failed to enqueue duplicate scan")
        }
    }

    fun cancelDuplicateScan() {
        try {
            WorkManager.getInstance(context)
                .cancelUniqueWork(DuplicateDetectionWorker.UNIQUE_WORK_NAME)
            Timber.i("WorkManagerScheduler: duplicate scan cancelled")
        } catch (e: Exception) {
            Timber.e(e, "WorkManagerScheduler: failed to cancel duplicate scan")
        }
    }

    // -------------------------------------------------------------------------
    // X.11: Background thumbnail preload (one-time per resource)
    // -------------------------------------------------------------------------

    /**
     * Enqueue a one-time thumbnail preload job for [resourceId].
     * Uses KEEP policy - if a job is already pending/running for this resource it is not replaced.
     *
     * @param resourceId ID of the network resource to preload thumbnails for.
     * @param wifiOnly If true, adds NetworkType.UNMETERED constraint (default: true).
     */
    fun scheduleThumbnailPreload(resourceId: Long, wifiOnly: Boolean = true) {
        try {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
                .setRequiresBatteryNotLow(true)
                .setRequiresStorageNotLow(true)
                .build()
            val inputData = Data.Builder()
                .putLong(ThumbnailPreloadWorker.KEY_RESOURCE_ID, resourceId)
                .build()
            val request = OneTimeWorkRequestBuilder<ThumbnailPreloadWorker>()
                .setConstraints(constraints)
                .setInputData(inputData)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, java.util.concurrent.TimeUnit.SECONDS)
                .addTag("thumbnail_preload")
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                ThumbnailPreloadWorker.workName(resourceId),
                ExistingWorkPolicy.KEEP,
                request
            )
            Timber.i("WorkManagerScheduler: queued thumbnail preload for resource $resourceId (wifiOnly=$wifiOnly)")
        } catch (e: Exception) {
            Timber.e(e, "WorkManagerScheduler: failed to schedule thumbnail preload for resource $resourceId")
        }
    }

    /** Cancel any pending/running thumbnail preload for [resourceId]. */
    fun cancelThumbnailPreload(resourceId: Long) {
        try {
            WorkManager.getInstance(context).cancelUniqueWork(ThumbnailPreloadWorker.workName(resourceId))
            Timber.i("WorkManagerScheduler: cancelled thumbnail preload for resource $resourceId")
        } catch (e: Exception) {
            Timber.e(e, "WorkManagerScheduler: failed to cancel thumbnail preload for resource $resourceId")
        }
    }

    /** Cancel ALL pending/running thumbnail preload jobs across all resources. */
    fun cancelAllThumbnailPreloads() {
        try {
            WorkManager.getInstance(context).cancelAllWorkByTag("thumbnail_preload")
            Timber.i("WorkManagerScheduler: cancelled all thumbnail preload jobs")
        } catch (e: Exception) {
            Timber.e(e, "WorkManagerScheduler: failed to cancel all thumbnail preloads")
        }
    }

    // -------------------------------------------------------------------------
    // Internal helpers
    // -------------------------------------------------------------------------

    /**
     * Stores a slot computed by [scheduleOperation] for a row that had none, so the screen shows the
     * moment the work request was really enqueued for. A row that gained a slot in the meantime is kept.
     */
    private fun persistInitialSlot(operationId: Long, slot: Long) {
        scope.launch {
            try {
                scheduledOperationRepository.getById(operationId)
                    ?.takeIf { it.nextRunAt == null }
                    ?.let { scheduledOperationRepository.update(it.copy(nextRunAt = slot)) }
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                Timber.w(e, "WorkManagerScheduler: could not store the initial slot of op=$operationId")
            }
        }
    }

    /**
     * After [requestId] reaches a terminal state, reschedule the next run of [operationId]
     * if the work succeeded. Called from scheduleOperation/runNow to break the self-scheduling
     * race that occurred when enqueueUniqueWork(REPLACE) was called inside doWork.
     */
    private fun observeAndReschedule(requestId: UUID, operationId: Long) {
        scope.launch {
            try {
                val workInfo = WorkManager.getInstance(context)
                    .getWorkInfoByIdFlow(requestId)
                    .filter { it?.state?.isFinished == true }
                    .first()
                if (workInfo?.state == WorkInfo.State.SUCCEEDED) {
                    val updated = scheduledOperationRepository.getById(operationId)
                    if (updated != null && updated.isEnabled) {
                        scheduleOperationUnlessPaused(updated)
                    }
                } else {
                    Timber.w("WorkManagerScheduler: op=$operationId finished with state=${workInfo?.state} - skipping reschedule")
                }
            } catch (e: Exception) {
                Timber.e(e, "WorkManagerScheduler: reschedule observer failed for op=$operationId")
            }
        }
    }

    /**
     * Enqueue a one-shot streaming-cache GC pass on app start.
     * Safe to call on every launch - WorkManager dedupes by unique name.
     *
     * @param ttlDays TTL in days for the eviction pass; `0` disables TTL eviction
     *   but still runs the verify-and-prune step.
     */
    fun scheduleStreamingCacheGc(ttlDays: Int = StreamingCacheStartupGcWorker.DEFAULT_TTL_DAYS) {
        try {
            val inputData = Data.Builder()
                .putInt(StreamingCacheStartupGcWorker.KEY_TTL_DAYS, ttlDays)
                .build()
            val request = OneTimeWorkRequestBuilder<StreamingCacheStartupGcWorker>()
                .setInputData(inputData)
                .setInitialDelay(30, TimeUnit.SECONDS)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                StreamingCacheStartupGcWorker.WORK_NAME,
                ExistingWorkPolicy.KEEP,
                request
            )
            Timber.i("WorkManagerScheduler: streaming-cache GC enqueued (ttlDays=$ttlDays)")
        } catch (e: Exception) {
            Timber.e(e, "WorkManagerScheduler: failed to enqueue streaming-cache GC")
        }
    }

    fun schedulePendingRevocation() {
        try {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

            val workRequest = PeriodicWorkRequestBuilder<PendingRevocationWorker>(
                repeatInterval = 6,
                repeatIntervalTimeUnit = TimeUnit.HOURS
            )
                .setConstraints(constraints)
                .setInitialDelay(2, TimeUnit.MINUTES)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()

            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                PendingRevocationWorker.WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                workRequest
            )
            Timber.i("WorkManagerScheduler: Pending revocation worker scheduled (every 6 h)")
        } catch (e: Exception) {
            Timber.e(e, "WorkManagerScheduler: Failed to schedule pending revocation worker")
        }
    }
}
