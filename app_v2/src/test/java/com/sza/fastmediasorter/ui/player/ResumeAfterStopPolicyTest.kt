package com.sza.fastmediasorter.ui.player

import android.content.Intent
import androidx.appcompat.app.AppCompatActivity
import com.sza.fastmediasorter.data.repository.CachedFileListRepository
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.SortMode
import com.sza.fastmediasorter.domain.usecase.ClearResumeStateUseCase
import com.sza.fastmediasorter.domain.usecase.GetMediaFilesUseCase
import com.sza.fastmediasorter.domain.usecase.GetResourcesUseCase
import com.sza.fastmediasorter.domain.usecase.SaveResumeStateUseCase
import com.sza.fastmediasorter.domain.usecase.launcher.LoadLauncherGadgetFilesUseCase
import com.sza.fastmediasorter.testing.createMediaFile
import com.sza.fastmediasorter.testing.createMediaResource
import com.sza.fastmediasorter.ui.main.helpers.MainResumePlaybackHelper
import com.sza.fastmediasorter.ui.player.helpers.PlayerResumeStateCoordinator
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        coEvery { getResources.getById(resourceId) } returns resource
        coEvery { cachedRepo.getCachedFiles(resourceId) } returns cachedFiles

        val useCase = LoadLauncherGadgetFilesUseCase(getResources, getMediaFiles, cachedRepo)
        val result = useCase(resourceId = resourceId, limit = 10, sortMode = null)

        val files = (result as LoadLauncherGadgetFilesUseCase.Result.Files).files
        assertEquals(listOf("adele_skyfall.mp3", "test.flac"), files.map { it.name })
    }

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
