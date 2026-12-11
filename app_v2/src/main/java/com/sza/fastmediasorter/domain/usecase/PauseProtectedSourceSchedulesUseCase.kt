package com.sza.fastmediasorter.domain.usecase

import com.sza.fastmediasorter.domain.model.ScheduledRunOutcome
import com.sza.fastmediasorter.domain.model.ScheduledRunStatus
import com.sza.fastmediasorter.domain.repository.ScheduledOperationRepository
import com.sza.fastmediasorter.worker.WorkManagerScheduler
import timber.log.Timber
import javax.inject.Inject

/**
 * Pauses every enabled scheduled operation whose source resource just gained or changed a PIN
 * (contract SOURCE-PIN 0.1 rule 2). Schedules created before the source was protected cannot keep
 * running unattended until the user re-enables or re-saves them with the source PIN.
 */
class PauseProtectedSourceSchedulesUseCase @Inject constructor(
    private val scheduledOperationRepository: ScheduledOperationRepository,
    private val workManagerScheduler: WorkManagerScheduler,
) {
    suspend operator fun invoke(resourceId: Long): Int {
        val affected = scheduledOperationRepository.getAllEnabled()
            .filter { it.sourceResourceId == resourceId }
        if (affected.isEmpty()) return 0
        val pausedStatus = ScheduledRunStatus.format(ScheduledRunOutcome.ERROR, PIN_CHANGED_PAUSE_MESSAGE)
        affected.forEach { op ->
            workManagerScheduler.cancelOperation(op.id)
            scheduledOperationRepository.update(
                op.copy(
                    isEnabled = false,
                    nextRunAt = null,
                    lastRunStatus = pausedStatus,
                )
            )
        }
        Timber.i(
            "PauseProtectedSourceSchedulesUseCase: paused %d schedule(s) for PIN-protected source id=%d",
            affected.size,
            resourceId,
        )
        return affected.size
    }

    companion object {
        const val PIN_CHANGED_PAUSE_MESSAGE =
            "Source PIN was added or changed - re-enable this schedule with the PIN"
    }
}
