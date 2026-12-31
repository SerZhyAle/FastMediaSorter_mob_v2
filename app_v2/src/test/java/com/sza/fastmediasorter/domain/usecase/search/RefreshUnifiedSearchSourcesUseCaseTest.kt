package com.sza.fastmediasorter.domain.usecase.search

import com.sza.fastmediasorter.core.capability.RemoteSourceAvailabilityGate
import com.sza.fastmediasorter.data.repository.CachedFileListRepository
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.usecase.GetMediaFilesUseCase
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class RefreshUnifiedSearchSourcesUseCaseTest {

    private val resourceRepository: ResourceRepository = mockk(relaxed = true)
    private val settingsRepository: SettingsRepository = mockk()
    private val getMediaFiles: GetMediaFilesUseCase = mockk()
    private val cachedRepository: CachedFileListRepository = mockk(relaxed = true)
    private val gate: RemoteSourceAvailabilityGate = mockk()

    private val offlineShare = MediaResource(
        id = 7L,
        name = "Backup NAS",
        path = "smb://backup/media",
        type = ResourceType.SMB,
        isAvailable = false,
        supportedMediaTypes = setOf(MediaType.IMAGE),
    )

    private val useCase = RefreshUnifiedSearchSourcesUseCase(
        resourceRepository = resourceRepository,
        settingsRepository = settingsRepository,
        getMediaFilesUseCase = getMediaFiles,
        cachedFileListRepository = cachedRepository,
        remoteSourceAvailabilityGate = gate,
        ioDispatcher = Dispatchers.Unconfined,
    )

    @Test
    fun `retries an unavailable share and marks it available once it answers`() = runTest {
        givenResource(offlineShare)
        givenScan(flowOf(listOf(file())))

        val result = useCase()

        assertEquals(1, result.refreshedCount)
        coVerify(exactly = 1) { resourceRepository.updateResource(offlineShare.copy(isAvailable = true)) }
    }

    @Test
    fun `reports a share that still does not answer and keeps its snapshot`() = runTest {
        givenResource(offlineShare)
        givenScan(flow { throw UnsupportedOperationException("library runtime failure") })

        val result = useCase()

        assertEquals(0, result.refreshedCount)
        assertEquals(listOf(offlineShare.id), result.failedSources.map { it.resourceId })
        coVerify(exactly = 0) { cachedRepository.saveCachedFiles(any(), any(), any(), any()) }
        coVerify(exactly = 0) { resourceRepository.updateResource(any()) }
    }

    private fun givenResource(resource: MediaResource) {
        every { settingsRepository.getSettings() } returns flowOf(AppSettings())
        every { gate.isEnabled(any<MediaResource>()) } returns true
        coEvery { resourceRepository.getAllResourcesSync() } returns listOf(resource)
        coEvery { resourceRepository.getResourceById(resource.id) } returns resource
    }

    private fun givenScan(scan: kotlinx.coroutines.flow.Flow<List<MediaFile>>) {
        every {
            getMediaFiles.invoke(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()
            )
        } returns scan
    }

    private fun file() = MediaFile(
        name = "a.jpg",
        path = "smb://backup/media/a.jpg",
        type = MediaType.IMAGE,
        size = 1L,
        createdDate = 1L,
    )
}
