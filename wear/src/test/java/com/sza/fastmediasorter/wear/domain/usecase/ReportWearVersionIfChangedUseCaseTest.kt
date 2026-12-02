package com.sza.fastmediasorter.wear.domain.usecase

import com.sza.fastmediasorter.wear.domain.repository.WearPreferencesRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Test

/**
 * S5021: the phone learns the watch's version only from a settings report, so the watch reports once
 * per installed version instead of waiting for a sync the owner may never press.
 */
class ReportWearVersionIfChangedUseCaseTest {

    private lateinit var preferences: WearPreferencesRepository
    private lateinit var report: ReportWearSettingsUseCase
    private lateinit var useCase: ReportWearVersionIfChangedUseCase

    @Before
    fun setup() {
        preferences = mockk()
        report = mockk()
        coEvery { report() } returns Result.success(Unit)
        useCase = ReportWearVersionIfChangedUseCase(preferences, report)
    }

    @Test
    fun `a watch that never reported sends its first report`() = runTest {
        every { preferences.reportedAppVersion } returns flowOf(null)

        useCase(CURRENT_VERSION)

        coVerify(exactly = 1) { report() }
    }

    @Test
    fun `a newer build than the one last reported sends a report`() = runTest {
        every { preferences.reportedAppVersion } returns flowOf(PREVIOUS_VERSION)

        useCase(CURRENT_VERSION)

        coVerify(exactly = 1) { report() }
    }

    @Test
    fun `the version already reported sends nothing`() = runTest {
        every { preferences.reportedAppVersion } returns flowOf(CURRENT_VERSION)

        useCase(CURRENT_VERSION)

        coVerify(exactly = 0) { report() }
    }

    private companion object {
        const val PREVIOUS_VERSION = "2.61.1270.229"
        const val CURRENT_VERSION = "2.61.2011.617"
    }
}
