package com.sza.fastmediasorter.domain.usecase.launcher

import com.sza.fastmediasorter.data.model.DeviceProfileType
import com.sza.fastmediasorter.data.preset.DeviceProfilePresetCsvDataSource
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.repository.DeviceProfileRepository
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

@Suppress("FunctionNaming")
class ResolveProfileLauncherDensityUseCaseTest {

    private val presetDataSource = mockk<DeviceProfilePresetCsvDataSource>()
    private val profileRepository = mockk<DeviceProfileRepository>(relaxed = true)
    private val useCase = ResolveProfileLauncherDensityUseCase(presetDataSource, profileRepository)

    @Test
    fun `forProfile snaps preset density for requested profile without mutating stored profile`() = runBlocking {
        every { presetDataSource.load() } returns mapOf(
            DeviceProfileType.HOME_TABLET to mapOf("launcherDensityFactor" to RAW_DENSE),
            DeviceProfileType.TV_MEDIA_BOX to emptyMap(),
        )

        val tabletDensity = useCase.forProfile(DeviceProfileType.HOME_TABLET)
        val tvDensity = useCase.forProfile(DeviceProfileType.TV_MEDIA_BOX)

        assertEquals(EXPECTED_SNAPPED_DENSE, tabletDensity, EXACT)
        assertEquals(AppSettings().launcherDensityFactor, tvDensity, EXACT)
        coVerify(exactly = 0) { profileRepository.saveProfile(any()) }
    }

    private companion object {
        const val RAW_DENSE = "1.22"
        const val EXPECTED_SNAPPED_DENSE = 1.25f
        const val EXACT = 0f
    }
}
