package com.sza.fastmediasorter.domain.usecase.streams

import com.sza.fastmediasorter.data.streams.StreamMarksAccountStore
import com.sza.fastmediasorter.domain.streams.StreamMarksAccountSyncState
import com.sza.fastmediasorter.domain.streams.StreamMarksSyncManager
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksCarrier
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** STREAM-MARKS-SYNC rule 25: the list leaves an account only when no sync is left that would publish it again. */
@OptIn(ExperimentalCoroutinesApi::class)
class ManageStreamMarksAccountsUseCaseTest {

    private val accounts = mockk<StreamMarksAccountStore>(relaxed = true)
    private val marks = mockk<SyncStreamMarksUseCase>(relaxed = true)
    private val carrier = mockk<StreamMarksCarrier>()
    private val states = MutableStateFlow<Map<String, StreamMarksAccountSyncState>>(
        mapOf(KEY to StreamMarksAccountSyncState.Syncing),
    )
    private val manager = mockk<StreamMarksSyncManager> { every { accountStates } returns states }
    private val useCase = ManageStreamMarksAccountsUseCase(accounts, manager, marks)

    @Test
    fun theListIsDeletedOnceTheManagerHasSeenTheAccountOff() = runTest {
        coEvery { accounts.carrierOf(KEY) } returns carrier

        val answer = async { useCase.deleteList(KEY) }
        runCurrent()
        coVerify(exactly = 1) { accounts.setEnabled(KEY, false) }
        coVerify(exactly = 0) { marks.withdraw(any()) }

        states.value = mapOf(KEY to StreamMarksAccountSyncState.Off)
        assertTrue(answer.await())
        coVerify(exactly = 1) { marks.withdraw(carrier) }
    }

    @Test
    fun anAccountThatIsGoneDeletesNothing() = runTest {
        coEvery { accounts.carrierOf(KEY) } returns null

        assertFalse(useCase.deleteList(KEY))
        coVerify(exactly = 0) { marks.withdraw(any()) }
    }

    private companion object {
        const val KEY = "exchange:1"
    }
}
