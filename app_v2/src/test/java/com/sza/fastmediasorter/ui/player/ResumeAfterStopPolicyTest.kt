package com.sza.fastmediasorter.ui.player

import android.content.Intent
import androidx.appcompat.app.AppCompatActivity
import com.sza.fastmediasorter.core.cache.MediaFilesCacheManager
import com.sza.fastmediasorter.core.capability.MediaCapabilities
import com.sza.fastmediasorter.data.local.LocalMediaScanner
import com.sza.fastmediasorter.data.repository.CachedFileListRepository
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.SortMode
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.usecase.ClearResumeStateUseCase
import com.sza.fastmediasorter.domain.usecase.GetMediaFilesUseCase
import com.sza.fastmediasorter.domain.usecase.GetResourcesUseCase
import com.sza.fastmediasorter.domain.usecase.ResolveScanFilterUseCase
import com.sza.fastmediasorter.domain.usecase.SaveResumeStateUseCase
import com.sza.fastmediasorter.domain.usecase.SizeFilter
import com.sza.fastmediasorter.domain.usecase.launcher.LoadLauncherGadgetFilesUseCase
import com.sza.fastmediasorter.testing.createMediaFile
import com.sza.fastmediasorter.testing.createMediaResource
import com.sza.fastmediasorter.ui.main.helpers.MainResumePlaybackHelper
import com.sza.fastmediasorter.ui.player.helpers.PlayerResumeStateCoordinator
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * S5318: verifies session context cleanup, skip-resume suppression on crash restart,
 * resource sort-order alignment in [LoadLauncherGadgetFilesUseCase], and explicit-exit
 * serialization in [PlayerResumeStateCoordinator].
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Suppress("FunctionNaming")
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ResumeAfterStopPolicyTest {

    @After
    fun resetServiceState() {
        AudioPlaybackService.isRunning = false
        AudioPlaybackService.clearSessionContext()
    }

    @Test
    fun `clearSessionContext resets resource index and original path`() {
        AudioPlaybackService.currentResourceId = 42L
        AudioPlaybackService.currentInitialIndex = 3
        AudioPlaybackService.currentOriginalPath = "/music/adele_skyfall.mp3"

        AudioPlaybackService.clearSessionContext()

        assertEquals(-1L, AudioPlaybackService.currentResourceId)
        assertEquals(0, AudioPlaybackService.currentInitialIndex)
        assertEquals("", AudioPlaybackService.currentOriginalPath)
    }

    @Test
    fun `shouldAttemptResume returns false when EXTRA_SKIP_RESUME is set`() {
        val helper = MainResumePlaybackHelper(
            activity = mockk<AppCompatActivity>(relaxed = true),
            binding = mockk(relaxed = true),
            settingsRepository = mockk(relaxed = true),
            resourceRepository = mockk(relaxed = true),
            getResumeStateUseCase = mockk(relaxed = true),
            clearResumeStateUseCase = mockk(relaxed = true),
            streamResumeStateRepository = mockk(relaxed = true),
            mediaAddressResolver = mockk(relaxed = true),
        )
        val restartIntent = Intent(Intent.ACTION_MAIN).apply {
            putExtra(MainResumePlaybackHelper.EXTRA_SKIP_RESUME, true)
        }

        assertFalse(helper.shouldAttemptResume(restartIntent))
    }

    @Test
    fun `LoadLauncherGadgetFilesUseCase uses resource sortMode when sortMode is null`() = runTest {
        val resourceId = 5318L
        val resource = createMediaResource(
            id = resourceId,
            name = "All Music",
            supportedMediaTypes = setOf(MediaType.AUDIO),
            sortMode = SortMode.NAME_ASC,
        )
        val cachedFiles = listOf(
            createMediaFile(
                name = "test.flac",
                path = "/music/test.flac",
                type = MediaType.AUDIO,
                createdDate = 200L,
                resourceId = resourceId,
            ),
            createMediaFile(
                name = "adele_skyfall.mp3",
                path = "/music/adele_skyfall.mp3",
                type = MediaType.AUDIO,
                createdDate = 100L,
                resourceId = resourceId,
            ),
        )
        val getResources = mockk<GetResourcesUseCase>()
        val getMediaFiles = mockk<GetMediaFilesUseCase>(relaxed = true)
        val cachedRepo = mockk<CachedFileListRepository>()
        val settingsRepo = mockk<SettingsRepository>()
        every { settingsRepo.getSettings() } returns flowOf(AppSettings())
        coEvery { getResources.getById(resourceId) } returns resource
        coEvery { cachedRepo.getCachedFiles(resourceId) } returns cachedFiles

        val useCase = LoadLauncherGadgetFilesUseCase(
            getResources = getResources,
            getMediaFiles = getMediaFiles,
            cachedFileListRepository = cachedRepo,
            settingsRepository = settingsRepo,
            resolveScanFilter = ResolveScanFilterUseCase(allCapabilities()),
        )
        val result = useCase(resourceId = resourceId, limit = 10, sortMode = null)

        val files = (result as LoadLauncherGadgetFilesUseCase.Result.Files).files
        assertEquals(listOf("adele_skyfall.mp3", "test.flac"), files.map { it.name })
    }

    @Test
    fun `LoadLauncherGadgetFilesUseCase passes resolved sizeFilter and showHiddenFiles to local scan`() = runTest {
        val resourceId = 5780L
        MediaFilesCacheManager.clearCache(resourceId)
        val resource = createMediaResource(
            id = resourceId,
            name = "All Images",
            path = LocalMediaScanner.VIRTUAL_PATH_ALL_IMAGES,
            supportedMediaTypes = setOf(MediaType.IMAGE, MediaType.GIF),
        )
        val settings = AppSettings(
            imageSizeMin = 1024L,
            imageSizeMax = 1024L,
            showHiddenFiles = true,
        )
        val getResources = mockk<GetResourcesUseCase>()
        val getMediaFiles = mockk<GetMediaFilesUseCase>()
        val cachedRepo = mockk<CachedFileListRepository>()
        val settingsRepo = mockk<SettingsRepository>()
        every { settingsRepo.getSettings() } returns flowOf(settings)
        coEvery { getResources.getById(resourceId) } returns resource
        coEvery { cachedRepo.getCachedFiles(resourceId) } returns null
        every {
            getMediaFiles(
                resource = any(),
                sortMode = any(),
                sizeFilter = match { it != null && it.imageSizeMin == 1024L && it.imageSizeMax == 1024L },
                useChunkedLoading = any(),
                maxFiles = any(),
                showHiddenFiles = true,
                onProgress = any(),
                currentPath = any(),
                isSubfolderMode = any(),
                forceFullScan = any(),
                progressiveLoading = any(),
            )
        } returns flowOf(emptyList())

        val useCase = LoadLauncherGadgetFilesUseCase(
            getResources = getResources,
            getMediaFiles = getMediaFiles,
            cachedFileListRepository = cachedRepo,
            settingsRepository = settingsRepo,
            resolveScanFilter = ResolveScanFilterUseCase(allCapabilities()),
        )
        val result = useCase(resourceId = resourceId, limit = 10, sortMode = SortMode.DATE_DESC)

        assertTrue(result is LoadLauncherGadgetFilesUseCase.Result.Unavailable)
        verify(exactly = 1) {
            getMediaFiles(
                resource = any(),
                sortMode = any(),
                sizeFilter = any<SizeFilter>(),
                useChunkedLoading = any(),
                maxFiles = any(),
                showHiddenFiles = true,
                onProgress = any(),
                currentPath = any(),
                isSubfolderMode = any(),
                forceFullScan = any(),
                progressiveLoading = any(),
            )
        }
    }

    @Test
    fun `LoadLauncherGadgetFilesUseCase drops cached files excluded by live imageSizeMax`() = runTest {
        val resourceId = 5781L
        MediaFilesCacheManager.clearCache(resourceId)
        val resource = createMediaResource(
            id = resourceId,
            name = "All Images",
            path = LocalMediaScanner.VIRTUAL_PATH_ALL_IMAGES,
            supportedMediaTypes = setOf(MediaType.IMAGE, MediaType.GIF),
        )
        val cachedFiles = listOf(
            createMediaFile(
                name = "small.jpg",
                path = "/storage/emulated/0/Pictures/small.jpg",
                type = MediaType.IMAGE,
                size = 1024L,
                resourceId = resourceId,
            ),
            createMediaFile(
                name = "large.jpg",
                path = "/storage/emulated/0/Pictures/large.jpg",
                type = MediaType.IMAGE,
                size = 2048L,
                resourceId = resourceId,
            ),
        )
        val getResources = mockk<GetResourcesUseCase>()
        val getMediaFiles = mockk<GetMediaFilesUseCase>(relaxed = true)
        val cachedRepo = mockk<CachedFileListRepository>()
        val settingsRepo = mockk<SettingsRepository>()
        every { settingsRepo.getSettings() } returns flowOf(
            AppSettings(imageSizeMin = 1024L, imageSizeMax = 1024L)
        )
        coEvery { getResources.getById(resourceId) } returns resource
        coEvery { cachedRepo.getCachedFiles(resourceId) } returns cachedFiles

        val useCase = LoadLauncherGadgetFilesUseCase(
            getResources = getResources,
            getMediaFiles = getMediaFiles,
            cachedFileListRepository = cachedRepo,
            settingsRepository = settingsRepo,
            resolveScanFilter = ResolveScanFilterUseCase(allCapabilities()),
        )
        val result = useCase(resourceId = resourceId, limit = 10, sortMode = SortMode.NAME_ASC)

        val files = (result as LoadLauncherGadgetFilesUseCase.Result.Files).files
        assertEquals(listOf("small.jpg"), files.map { it.name })
    }

    private fun allCapabilities(): MediaCapabilities = MediaCapabilities(
        supportsVideo = true,
        supportsAudio = true,
        supportsImages = true,
        supportsDocuments = true,
        supportsEpub = true,
        supportsCloud = true,
        supportsLocalNetworkSources = true,
        supportsDefaultPlayer = true,
        supportsCast = true,
        supportsMicRecording = true,
        supportsVrPlayer = true,
        supportsWearCompanion = true,
    )

    @Test
    fun `coordinator clear blocks subsequent saves and completes when scope cancels`() = runTest {
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        val clearGate = CompletableDeferred<Unit>()
        val clearUseCase = mockk<ClearResumeStateUseCase>()
        val saveUseCase = mockk<SaveResumeStateUseCase>(relaxed = true)
        coEvery { clearUseCase("w1") } coAnswers { clearGate.await() }

        val coordinator = PlayerResumeStateCoordinator(
            scope = scope,
            windowId = "w1",
            resourceId = 5L,
            clearResumeStateUseCase = clearUseCase,
            saveResumeStateUseCase = saveUseCase,
        )
        val playingState = PlayerViewModel.PlayerState(
            files = listOf(
                createMediaFile(name = "song.mp3", path = "/music/song.mp3", type = MediaType.AUDIO)
            ),
            currentIndex = 0,
            resource = createMediaResource(id = 5L, name = "Music"),
            isPaused = false,
        )

        coordinator.clear()
        scope.cancel()
        clearGate.complete(Unit)
        coordinator.save(playingState)

        coVerify(exactly = 1) { clearUseCase("w1") }
        coVerify(exactly = 0) { saveUseCase(any(), any()) }
    }

    @Test
    fun `coordinator clear waits for in-flight save before clearing`() = runTest {
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        val saveGate = CompletableDeferred<Unit>()
        val clearUseCase = mockk<ClearResumeStateUseCase>(relaxed = true)
        val saveUseCase = mockk<SaveResumeStateUseCase>()
        coEvery { saveUseCase("w1", any()) } coAnswers { saveGate.await() }

        val coordinator = PlayerResumeStateCoordinator(
            scope = scope,
            windowId = "w1",
            resourceId = 5L,
            clearResumeStateUseCase = clearUseCase,
            saveResumeStateUseCase = saveUseCase,
        )
        val playingState = PlayerViewModel.PlayerState(
            files = listOf(
                createMediaFile(name = "song.mp3", path = "/music/song.mp3", type = MediaType.AUDIO)
            ),
            currentIndex = 0,
            resource = createMediaResource(id = 5L, name = "Music"),
            isPaused = false,
        )

        coordinator.save(playingState)
        coordinator.clear()
        coVerify(exactly = 0) { clearUseCase(any()) }

        saveGate.complete(Unit)
        coVerify(exactly = 1) { clearUseCase("w1") }
    }
}
