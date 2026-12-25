package com.sza.fastmediasorter.domain.usecase.streams

import com.sza.fastmediasorter.data.repository.StreamCollectionRepository
import com.sza.fastmediasorter.data.repository.StreamSourceRepository
import com.sza.fastmediasorter.data.repository.settings.StreamsSessionStore
import com.sza.fastmediasorter.domain.streams.marks.StreamMarksRecordStore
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

        val marks = mockk<StreamMarksRecordStore>(relaxed = true)

        coEvery { streamSourceRepository.inTransaction<Int>(any()) } coAnswers {
            val block = firstArg<suspend () -> Int>()
            block()
        }
        coEvery { streamSourceRepository.deleteAll() } returns REMOVED_CHANNEL_COUNT

        val useCase = ClearStreamsDatabaseUseCase(
            streamSourceRepository = streamSourceRepository,
            streamCollectionRepository = streamCollectionRepository,
            streamsSessionStore = streamsSessionStore,
            marks = marks,
        )

        val removed = useCase()

        assertEquals(REMOVED_CHANNEL_COUNT, removed)
        coVerifyOrder {
            marks.forget()
            streamSourceRepository.inTransaction<Int>(any())
            streamSourceRepository.deleteAll()
            streamCollectionRepository.clearAll()
            marks.forget()
            streamsSessionStore.clear()
        }
    }

    @Test
    fun `clearing the downloads forgets the synced marks around the wipe`() = runTest {
        val repository = mockk<StreamSourceRepository>()
        val marks = mockk<StreamMarksRecordStore>(relaxed = true)
        coEvery { repository.deleteAllDownloaded() } returns REMOVED_CHANNEL_COUNT

        assertEquals(REMOVED_CHANNEL_COUNT, ClearDownloadedStreamsUseCase(repository, marks)())

        coVerifyOrder {
            marks.forget()
            repository.deleteAllDownloaded()
            marks.forget()
        }
    }

    private companion object {
        const val REMOVED_CHANNEL_COUNT = 42
    }
}
