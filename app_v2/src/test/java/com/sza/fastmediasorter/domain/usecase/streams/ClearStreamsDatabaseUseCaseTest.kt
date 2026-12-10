package com.sza.fastmediasorter.domain.usecase.streams

import com.sza.fastmediasorter.data.repository.StreamCollectionRepository
import com.sza.fastmediasorter.data.repository.StreamSourceRepository
import com.sza.fastmediasorter.data.repository.settings.StreamsSessionStore
import io.mockk.coEvery
import io.mockk.coVerifyOrder
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class ClearStreamsDatabaseUseCaseTest {

    @Test
    fun `invoke clears sources collections and session store and returns removed count`() = runTest {
        val streamSourceRepository = mockk<StreamSourceRepository>()
        val streamCollectionRepository = mockk<StreamCollectionRepository>(relaxed = true)
        val streamsSessionStore = mockk<StreamsSessionStore>(relaxed = true)

        coEvery { streamSourceRepository.inTransaction<Int>(any()) } coAnswers {
            val block = firstArg<suspend () -> Int>()
            block()
        }
        coEvery { streamSourceRepository.deleteAll() } returns REMOVED_CHANNEL_COUNT

        val useCase = ClearStreamsDatabaseUseCase(
            streamSourceRepository = streamSourceRepository,
            streamCollectionRepository = streamCollectionRepository,
            streamsSessionStore = streamsSessionStore,
        )

        val removed = useCase()

        assertEquals(REMOVED_CHANNEL_COUNT, removed)
        coVerifyOrder {
            streamSourceRepository.inTransaction<Int>(any())
            streamSourceRepository.deleteAll()
            streamCollectionRepository.clearAll()
            streamsSessionStore.clear()
        }
    }

    private companion object {
        const val REMOVED_CHANNEL_COUNT = 42
    }
}
