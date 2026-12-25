package com.sza.fastmediasorter.domain.usecase

import com.sza.fastmediasorter.data.local.LocalMediaScanner
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.testing.createMediaResource
import com.sza.fastmediasorter.testing.fakes.FakeResourceRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RefreshResourceFileCountsUseCaseTest {

    private val repository = FakeResourceRepository()
    private val settingsRepository = mockk<SettingsRepository> {
        every { getSettings() } returns flowOf(mockk<AppSettings>(relaxed = true))
    }
    private val scanner = mockk<MediaScanner>()
    private val scannerFactory = mockk<MediaScannerFactory> {
        every { getScanner(any()) } returns scanner
    }
    private val resolveScanFilter = mockk<ResolveScanFilterUseCase> {
        every { this@mockk.invoke(any(), any()) } returns ScanFilter(emptySet(), mockk(relaxed = true))
    }
    private val useCase = RefreshResourceFileCountsUseCase(
        repository,
        settingsRepository,
        scannerFactory,
        resolveScanFilter,
    )

    @Test
    fun `an edit made during the scan survives the count write`() = runTest {
        repository.setResources(listOf(createMediaResource(id = 7L, name = "Before", fileCount = 1)))
        coEvery { scanner.getFileCount(any(), any(), any(), any(), any(), any()) } coAnswers {
            repository.setResources(listOf(repository.resources.single().copy(name = "Renamed")))
            42
        }

        useCase(listOf(7L))

        val stored = repository.resources.single()
        assertEquals(42, stored.fileCount)
        assertEquals("Renamed", stored.name)
        assertTrue(repository.updatedResources.isEmpty())
    }

    @Test
    fun `an unchanged count writes nothing`() = runTest {
        repository.setResources(listOf(createMediaResource(id = 7L, fileCount = 5)))
        coEvery { scanner.getFileCount(any(), any(), any(), any(), any(), any()) } returns 5

        useCase(listOf(7L))

        assertEquals(5, repository.resources.single().fileCount)
        assertTrue(repository.updatedResources.isEmpty())
    }

    @Test
    fun `local refresh cascades to non-PIN virtual aggregates and recursive ancestor`() = runTest {
        val child = createMediaResource(
            id = 1L,
            path = "/storage/emulated/0/Download/sub",
            type = ResourceType.LOCAL,
            fileCount = 1,
        )
        val ancestor = createMediaResource(
            id = 2L,
            path = "/storage/emulated/0/Download",
            type = ResourceType.LOCAL,
            scanSubdirectories = true,
            fileCount = 1,
        )
        val virtualImages = createMediaResource(
            id = 3L,
            path = LocalMediaScanner.VIRTUAL_PATH_ALL_IMAGES,
            type = ResourceType.LOCAL,
            fileCount = 1,
        )
        val pinProtected = createMediaResource(
            id = 4L,
            path = LocalMediaScanner.VIRTUAL_PATH_ALL_DOCS,
            type = ResourceType.LOCAL,
            accessPin = "1234",
            fileCount = 1,
        )
        repository.setResources(listOf(child, ancestor, virtualImages, pinProtected))
        coEvery { scanner.getFileCount(any(), any(), any(), any(), any(), any()) } returns 9

        useCase(listOf(1L))

        assertEquals(9, repository.resources.first { it.id == 1L }.fileCount)
        assertEquals(9, repository.resources.first { it.id == 2L }.fileCount)
        assertEquals(9, repository.resources.first { it.id == 3L }.fileCount)
        assertEquals(1, repository.resources.first { it.id == 4L }.fileCount)
    }

    @Test
    fun `refreshLocalAndVirtualCounts updates matching local and virtual paths`() = runTest {
        val camera = createMediaResource(
            id = 10L,
            path = LocalMediaScanner.VIRTUAL_PATH_CAMERA_PHOTOS,
            type = ResourceType.LOCAL,
            fileCount = 6,
        )
        val dcim = createMediaResource(
            id = 11L,
            path = "/storage/emulated/0/DCIM",
            type = ResourceType.LOCAL,
            scanSubdirectories = true,
            fileCount = 6,
        )
        val unrelated = createMediaResource(
            id = 12L,
            path = "/storage/emulated/0/Pictures",
            type = ResourceType.LOCAL,
            scanSubdirectories = true,
            fileCount = 2,
        )
        repository.setResources(listOf(camera, dcim, unrelated))
        coEvery { scanner.getFileCount(any(), any(), any(), any(), any(), any()) } returns 7

        useCase.refreshLocalAndVirtualCounts(listOf("/storage/emulated/0/DCIM/Camera/IMG_1.jpg"))

        coVerify(exactly = 1) {
            scanner.getFileCount(LocalMediaScanner.VIRTUAL_PATH_CAMERA_PHOTOS, any(), any(), any(), any(), any())
        }
        coVerify(exactly = 1) {
            scanner.getFileCount("/storage/emulated/0/DCIM", any(), any(), any(), any(), any())
        }
        coVerify(exactly = 0) {
            scanner.getFileCount("/storage/emulated/0/Pictures", any(), any(), any(), any(), any())
        }
    }

    @Test
    fun `subfolder mode counts via listDirectoryContents and forwards showHiddenFiles`() = runTest {
        val downloads = createMediaResource(
            id = 20L,
            path = "/storage/emulated/0/Download",
            type = ResourceType.LOCAL,
            scanSubdirectories = true,
            showSubfoldersAsItems = true,
            showHiddenFiles = true,
            fileCount = 4,
        )
        repository.setResources(listOf(downloads))
        val listed = List(8) { index ->
            MediaFile(
                name = "item_$index",
                path = "/storage/emulated/0/Download/item_$index",
                size = 1L,
                createdDate = 1L,
                type = MediaType.BINARY_OTHER,
            )
        }
        coEvery {
            scanner.listDirectoryContents(
                path = "/storage/emulated/0/Download",
                supportedTypes = any(),
                sizeFilter = any(),
                credentialsId = any(),
                showHiddenFiles = true,
            )
        } returns listed

        useCase(listOf(20L))

        assertEquals(8, repository.resources.single().fileCount)
        coVerify(exactly = 1) {
            scanner.listDirectoryContents("/storage/emulated/0/Download", any(), any(), any(), true)
        }
        coVerify(exactly = 0) {
            scanner.getFileCount("/storage/emulated/0/Download", any(), any(), any(), any(), any())
        }
    }
}
