package com.sza.fastmediasorter.domain.usecase

import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.repository.StatisticsRepository
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Test

/** USAGE-STATISTICS 0.1: switching collection off erases the detailed counters, switching it on keeps them. */
class SetStatisticsCollectionEnabledUseCaseTest {

    private val settings = mockk<SettingsRepository>(relaxed = true)
    private val statistics = mockk<StatisticsRepository>(relaxed = true)
    private val useCase = SetStatisticsCollectionEnabledUseCase(settings, statistics)

    @Test
    fun `switching collection off stores the flag and then wipes the detailed counters`() = runTest {
        useCase(false)

        coVerifyOrder {
            settings.setStatisticsEnabled(false)
            statistics.wipeDetailed()
        }
    }

    @Test
    fun `switching collection on keeps the stored counters`() = runTest {
        useCase(true)

        coVerify(exactly = 1) { settings.setStatisticsEnabled(true) }
        coVerify(exactly = 0) { statistics.wipeDetailed() }
    }
}
