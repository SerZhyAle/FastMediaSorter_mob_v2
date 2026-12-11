package com.sza.fastmediasorter.domain.usecase

import com.sza.fastmediasorter.domain.model.ScheduledRunStatus
import com.sza.fastmediasorter.testing.createScheduledOperation
import com.sza.fastmediasorter.testing.fakes.FakeScheduledOperationRepository
import com.sza.fastmediasorter.worker.WorkManagerScheduler
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PauseProtectedSourceSchedulesUseCaseTest {

    private val scheduledRepo = FakeScheduledOperationRepository()
    private val scheduler = mockk<WorkManagerScheduler>(relaxed = true)
    private val useCase = PauseProtectedSourceSchedulesUseCase(scheduledRepo, scheduler)

    @Test
    fun `pauses and cancels enabled schedules for the protected source only`() = runTest {
        val targetEnabled = createScheduledOperation(
            id = 1L,
            isEnabled = true,
            sourceResourceId = 10L,
            nextRunAt = 50_000L,
        )
        val targetAlreadyDisabled = createScheduledOperation(
            id = 2L,
            isEnabled = false,
            sourceResourceId = 10L,
            lastRunStatus = ScheduledRunStatus.OK,
        )
        val otherSourceEnabled = createScheduledOperation(
            id = 3L,
            isEnabled = true,
            sourceResourceId = 20L,
            nextRunAt = 60_000L,
        )
        scheduledRepo.setOperations(listOf(targetEnabled, targetAlreadyDisabled, otherSourceEnabled))

        val pausedCount = useCase(10L)

        assertEquals(1, pausedCount)
        verify(exactly = 1) { scheduler.cancelOperation(1L) }
        verify(exactly = 0) { scheduler.cancelOperation(2L) }
        verify(exactly = 0) { scheduler.cancelOperation(3L) }

        val updatedTarget = scheduledRepo.getById(1L)!!
        assertFalse(updatedTarget.isEnabled)
        assertNull(updatedTarget.nextRunAt)
        assertTrue(
            updatedTarget.lastRunStatus.orEmpty()
                .contains(PauseProtectedSourceSchedulesUseCase.PIN_CHANGED_PAUSE_MESSAGE)
        )

        assertEquals(ScheduledRunStatus.OK, scheduledRepo.getById(2L)!!.lastRunStatus)
        assertTrue(scheduledRepo.getById(3L)!!.isEnabled)
    }
}
