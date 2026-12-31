package com.sza.fastmediasorter.domain.usecase.search

import com.sza.fastmediasorter.core.capability.MediaCapabilities
import com.sza.fastmediasorter.core.capability.RemoteSourceAvailabilityGate
import com.sza.fastmediasorter.data.repository.CachedFileListRepository
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.model.search.SkippedSourceReason
import com.sza.fastmediasorter.domain.model.search.UnifiedSearchFilter
import com.sza.fastmediasorter.domain.repository.FavoritesRepository
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.usecase.MediaScanner
import com.sza.fastmediasorter.domain.usecase.MediaScannerFactory
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ExecuteUnifiedSearchUseCaseTest {

    @Test
    fun `combines local and cached remote results while skipping locked, offline, and disabled sources`() = runTest {
        val cachedRepo = mockk<CachedFileListRepository>()
        coEvery { cachedRepo.getCachedFiles(2L) } returns listOf(nasFile())
        val useCase = buildUseCase(cachedRepo)

        val outcome = useCase(UnifiedSearchFilter(query = "vacation"))

        assertEquals(2, outcome.results.size)
        assertEquals("vacation_01.jpg", outcome.results[0].file.name)
        assertEquals("Camera", outcome.results[0].resourceName)
        assertEquals(false, outcome.results[0].fromCache)
        assertEquals("vacation_02.jpg", outcome.results[1].file.name)
        assertEquals("Home NAS", outcome.results[1].resourceName)
        assertEquals(true, outcome.results[1].fromCache)
        assertTrue(outcome.usedCachedRemote)
        assertTrue(outcome.hasRefreshableRemoteSources)

        val skippedByReason = outcome.skippedSources.associate { it.resourceName to it.reason }
        assertEquals(SkippedSourceReason.PIN_LOCKED, skippedByReason["Private"])
        assertEquals(SkippedSourceReason.OFFLINE, skippedByReason["Backup NAS"])
        assertEquals(SkippedSourceReason.DISABLED, skippedByReason["Drive"])
        coVerify(exactly = 0) { cachedRepo.getCachedFiles(3L) }
    }

    @Test
    fun `shows one hit per local file, owned by the deepest real folder`() = runTest {
        val useCase = buildUseCase(mockk(), overlappingResources())

        val outcome = useCase(UnifiedSearchFilter(query = "vacation"))

        assertEquals(listOf("Trips"), outcome.results.map { it.resourceName })
    }

    @Test
    fun `offers the online refresh when the only remote source is offline`() = runTest {
        val offlineOnly = sampleResources().filter { it.name == "Backup NAS" }
        val useCase = buildUseCase(mockk(), offlineOnly)

        val outcome = useCase(UnifiedSearchFilter(query = "vacation"))

        assertTrue(outcome.hasRefreshableRemoteSources)
    }

    private fun overlappingResources(): List<MediaResource> = listOf(
        "virtual://all_images" to "All images",
        "/storage/emulated/0/DCIM" to "Camera",
        "/storage/emulated/0/DCIM/Trips" to "Trips",
    ).mapIndexed { index, (path, name) ->
        MediaResource(
            id = index + 1L,
            name = name,
            path = path,
            type = ResourceType.LOCAL,
            supportedMediaTypes = setOf(MediaType.IMAGE),
        )
    }

    private fun buildUseCase(
        cachedRepo: CachedFileListRepository,
        resources: List<MediaResource> = sampleResources(),
    ): ExecuteUnifiedSearchUseCase {
        val resourceRepo = mockk<ResourceRepository>()
        coEvery { resourceRepo.getAllResourcesSync() } returns resources
        val favoritesRepo = mockk<FavoritesRepository>()
        coEvery { favoritesRepo.getFileFavoritesSync() } returns emptyList()
        val settingsRepo = mockk<SettingsRepository>()
        every { settingsRepo.getSettings() } returns flowOf(AppSettings(allFiles = false, showHiddenFiles = false))
        val localScanner = mockk<MediaScanner>()
        coEvery {
            localScanner.scanFolder(
                path = any(),
                supportedTypes = any(),
                sizeFilter = null,
                credentialsId = null,
                scanSubdirectories = false,
                showHiddenFiles = false,
                onProgress = null,
            )
        } returns listOf(localFile(), hiddenLocalFile())
        val scannerFactory = mockk<MediaScannerFactory>()
        every { scannerFactory.getScanner(ResourceType.LOCAL) } returns localScanner
        val gate = mockk<RemoteSourceAvailabilityGate>()
        every { gate.isEnabled(any<MediaResource>()) } answers { firstArg<MediaResource>().id != 5L }
        val capabilities = mockk<MediaCapabilities>(relaxed = true)
        every { capabilities.supportsImages } returns true

        return ExecuteUnifiedSearchUseCase(
            resourceRepository = resourceRepo,
            favoritesRepository = favoritesRepo,
            settingsRepository = settingsRepo,
            cachedFileListRepository = cachedRepo,
            mediaScannerFactory = scannerFactory,
            remoteSourceAvailabilityGate = gate,
            mediaCapabilities = capabilities,
            ioDispatcher = Dispatchers.Unconfined,
        )
    }

    private fun sampleResources(): List<MediaResource> = listOf(
        MediaResource(
            id = 1L,
            name = "Camera",
            path = "/storage/emulated/0/DCIM",
            type = ResourceType.LOCAL,
            supportedMediaTypes = setOf(MediaType.IMAGE),
        ),
        MediaResource(
            id = 2L,
            name = "Home NAS",
            path = "smb://nas/photos",
            type = ResourceType.SMB,
            supportedMediaTypes = setOf(MediaType.IMAGE),
        ),
        MediaResource(
            id = 3L,
            name = "Private",
            path = "/storage/emulated/0/Private",
            type = ResourceType.LOCAL,
            accessPin = "1234",
            pinRequired = true,
        ),
        MediaResource(
            id = 4L,
            name = "Backup NAS",
            path = "smb://backup/media",
            type = ResourceType.SMB,
            isAvailable = false,
        ),
        MediaResource(
            id = 5L,
            name = "Drive",
            path = "cloud://gdrive/root",
            type = ResourceType.CLOUD,
        ),
    )

    private fun localFile(): MediaFile = MediaFile(
        name = "vacation_01.jpg",
        path = "/storage/emulated/0/DCIM/Trips/vacation_01.jpg",
        type = MediaType.IMAGE,
        size = FILE_SIZE,
        createdDate = TIMESTAMP_NEW,
        lastModified = TIMESTAMP_NEW,
    )

    private fun hiddenLocalFile(): MediaFile = MediaFile(
        name = ".vacation_secret.jpg",
        path = "/storage/emulated/0/DCIM/.vacation_secret.jpg",
        type = MediaType.IMAGE,
        size = FILE_SIZE,
        createdDate = TIMESTAMP_NEW,
        lastModified = TIMESTAMP_NEW,
    )

    private fun nasFile(): MediaFile = MediaFile(
        name = "vacation_02.jpg",
        path = "smb://nas/photos/2026/vacation_02.jpg",
        type = MediaType.IMAGE,
        size = FILE_SIZE,
        createdDate = TIMESTAMP_OLD,
        lastModified = TIMESTAMP_OLD,
    )

    private companion object {
        const val FILE_SIZE = 4096L
        const val TIMESTAMP_NEW = 1_800_000_000_000L
        const val TIMESTAMP_OLD = 1_799_000_000_000L
    }
}
