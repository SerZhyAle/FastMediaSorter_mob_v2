package com.sza.fastmediasorter.domain.usecase

import com.sza.fastmediasorter.core.capability.RemoteSourceAvailabilityGate
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.testing.createMediaResource
import com.sza.fastmediasorter.testing.fakes.FakeResourceRepository
import com.sza.fastmediasorter.testing.fakes.FakeSettingsRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SyncNetworkResourcesUseCaseTest {

    private val resourceRepository = FakeResourceRepository()
    private val settingsRepository = FakeSettingsRepository()
    private val scannerFactory = mockk<MediaScannerFactory>()
    private val scanner = mockk<MediaScanner>()
    private val remoteSourceGate = mockk<RemoteSourceAvailabilityGate>()

    private lateinit var useCase: SyncNetworkResourcesUseCase

    @Before
    fun setup() {
        every { scannerFactory.getScanner(any()) } returns scanner
        // Gate every resource as enabled so sync is not short-circuited by S0391 availability filtering.
        every { remoteSourceGate.isEnabled(any<MediaResource>()) } returns true
        useCase = SyncNetworkResourcesUseCase(resourceRepository, settingsRepository, scannerFactory, remoteSourceGate)
    }

    @Test
    fun `syncAll returns zero when no network resources exist`() = runTest {
        resourceRepository.setResources(listOf(createMediaResource(id = 1L, type = ResourceType.LOCAL)))

        val result = useCase.syncAll()

        assertEquals(0, result.getOrThrow())
    }

    @Test
    fun `syncAll updates file count and reports success count`() = runTest {
        resourceRepository.setResources(
            listOf(
                createMediaResource(id = 1L, type = ResourceType.SMB, path = "smb://h/a"),
                createMediaResource(id = 2L, type = ResourceType.SFTP, path = "sftp://h/b"),
                createMediaResource(id = 3L, type = ResourceType.LOCAL), // excluded
            )
        )
        coEvery { scanner.getFileCount(any(), any(), any(), any(), any(), any()) } returns 42

        val result = useCase.syncAll()

        assertEquals(2, result.getOrThrow())
        val synced = resourceRepository.resources.filter { it.type != ResourceType.LOCAL }
        assertTrue(synced.all { it.fileCount == 42 && it.lastSyncDate != null })
        assertTrue(resourceRepository.updatedResources.isEmpty())
    }

    @Test
    fun `syncAll swallows per-resource failure and continues`() = runTest {
        resourceRepository.setResources(
            listOf(
                createMediaResource(id = 1L, type = ResourceType.SMB, path = "smb://h/a"),
                createMediaResource(id = 2L, type = ResourceType.FTP, path = "ftp://h/b"),
            )
        )
        coEvery { scanner.getFileCount("smb://h/a", any(), any(), any(), any(), any()) } throws RuntimeException("io")
        coEvery { scanner.getFileCount("ftp://h/b", any(), any(), any(), any(), any()) } returns 5

        val result = useCase.syncAll()

        assertEquals(1, result.getOrThrow())
    }

    @Test
    fun `syncAll reports progress for each resource`() = runTest {
        resourceRepository.setResources(
            listOf(createMediaResource(id = 1L, type = ResourceType.SMB, path = "smb://h/a"))
        )
        coEvery { scanner.getFileCount(any(), any(), any(), any(), any(), any()) } returns 1
        val progress = mutableListOf<Triple<Int, Int, Int>>()

        useCase.syncAll { processed, total, success -> progress.add(Triple(processed, total, success)) }

        // Initial (0,1,0) plus post-processing (1,1,1).
        assertEquals(Triple(0, 1, 0), progress.first())
        assertEquals(Triple(1, 1, 1), progress.last())
    }

    @Test
    fun `syncSingle fails when resource not found`() = runTest {
        resourceRepository.setResources(emptyList())

        val result = useCase.syncSingle(99L)

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is IllegalArgumentException)
    }

    @Test
    fun `syncSingle fails for non-network resource`() = runTest {
        resourceRepository.setResources(listOf(createMediaResource(id = 1L, type = ResourceType.LOCAL)))

        val result = useCase.syncSingle(1L)

        assertTrue(result.isFailure)
    }

    @Test
    fun `syncSingle updates network resource and succeeds`() = runTest {
        resourceRepository.setResources(
            listOf(createMediaResource(id = 1L, type = ResourceType.SMB, path = "smb://h/a"))
        )
        coEvery { scanner.getFileCount(any(), any(), any(), any(), any(), any()) } returns 99

        val result = useCase.syncSingle(1L)

        assertTrue(result.isSuccess)
        assertEquals(99, resourceRepository.resources.single().fileCount)
    }

    @Test
    fun `syncAll keeps an edit made while the scan ran`() = runTest {
        resourceRepository.setResources(
            listOf(createMediaResource(id = 1L, type = ResourceType.SMB, path = "smb://h/a", name = "Old"))
        )
        coEvery { scanner.getFileCount(any(), any(), any(), any(), any(), any()) } coAnswers {
            renameDuringScan()
            7
        }

        useCase.syncAll()

        val row = resourceRepository.resources.single()
        assertEquals("Renamed", row.name)
        assertEquals(7, row.fileCount)
    }

    @Test
    fun `syncSingle keeps an edit made while the scan ran`() = runTest {
        resourceRepository.setResources(
            listOf(createMediaResource(id = 1L, type = ResourceType.FTP, path = "ftp://h/a", name = "Old"))
        )
        coEvery { scanner.getFileCount(any(), any(), any(), any(), any(), any()) } coAnswers {
            renameDuringScan()
            3
        }

        useCase.syncSingle(1L)

        val row = resourceRepository.resources.single()
        assertEquals("Renamed", row.name)
        assertEquals(3, row.fileCount)
    }

    @Test
    fun `syncAll skips PIN-protected network resources`() = runTest {
        resourceRepository.setResources(
            listOf(
                createMediaResource(id = 1L, type = ResourceType.SMB, path = "smb://h/open"),
                createMediaResource(id = 2L, type = ResourceType.SMB, path = "smb://h/locked", accessPin = "1234"),
            )
        )
        coEvery { scanner.getFileCount("smb://h/open", any(), any(), any(), any(), any()) } returns 11

        val result = useCase.syncAll()

        assertEquals(1, result.getOrThrow())
        assertEquals(11, resourceRepository.resources.first { it.id == 1L }.fileCount)
        assertEquals(0, resourceRepository.resources.first { it.id == 2L }.fileCount)
    }

    private fun renameDuringScan() {
        resourceRepository.resources[0] = resourceRepository.resources[0].copy(name = "Renamed")
    }
}
