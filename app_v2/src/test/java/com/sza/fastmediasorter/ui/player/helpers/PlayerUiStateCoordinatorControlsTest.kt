package com.sza.fastmediasorter.ui.player.helpers

import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import androidx.core.view.isVisible
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.ActivityPlayerUnifiedBinding
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.ui.player.PlayerViewModel
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PlayerUiStateCoordinatorControlsTest {

    private lateinit var binding: ActivityPlayerUnifiedBinding
    private val scope = TestScope(StandardTestDispatcher())

    @Before
    fun setUp() {
        val context = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.Theme_FastMediaSorter_App)
        binding = ActivityPlayerUnifiedBinding.inflate(LayoutInflater.from(context))
    }

    private fun render(
        type: MediaType,
        showCommandPanel: Boolean,
        showControls: Boolean,
        useTouchZones: Boolean,
        animatedContent: Boolean,
        inPipMode: Boolean = false,
    ) {
        val file = MediaFile(
            name = "sample",
            path = "/nonexistent/sample",
            type = type,
            size = 1L,
            createdDate = 0L,
        )
        val callback = mockk<PlayerUiStateCoordinator.Callback>(relaxed = true) {
            every { isActivityAlive() } returns true
            every { getCurrentSettings() } returns null
            every { getCurrentFilePath() } returns file.path
            every { isImageVisible() } returns true
            every { hasImageDrawable() } returns true
            every { isSlideshowModeRequested() } returns false
            every { getUseTouchZones() } returns useTouchZones
            every { isCurrentAnimatedContent() } returns animatedContent
            every { isInPipMode() } returns inPipMode
            every { isTvExperience() } returns true
        }
        val coordinator = PlayerUiStateCoordinator(
            binding = binding,
            settingsRepository = mockk<SettingsRepository>(relaxed = true),
            coroutineScope = scope,
            callback = callback,
        )
        val state = PlayerViewModel.PlayerState(
            files = listOf(file),
            showCommandPanel = showCommandPanel,
            showControls = showControls,
        )
        coordinator.updateUI(state)
    }

    @Test
    fun `fullscreen animated gif shows controlsOverlay when showControls is true despite touch zones`() {
        render(
            type = MediaType.GIF,
            showCommandPanel = false,
            showControls = true,
            useTouchZones = true,
            animatedContent = true,
        )

        assertTrue(binding.controlsOverlay.isVisible)
    }

    @Test
    fun `fullscreen animated gif keeps controlsOverlay hidden when showControls is false`() {
        render(
            type = MediaType.GIF,
            showCommandPanel = false,
            showControls = false,
            useTouchZones = true,
            animatedContent = true,
        )

        assertFalse(binding.controlsOverlay.isVisible)
    }

    @Test
    fun `command panel mode hides controlsOverlay for animated gif even when showControls is true`() {
        render(
            type = MediaType.GIF,
            showCommandPanel = true,
            showControls = true,
            useTouchZones = true,
            animatedContent = true,
        )

        assertFalse(binding.controlsOverlay.isVisible)
    }

    @Test
    fun `fullscreen static image keeps controlsOverlay hidden when touch zones are enabled`() {
        render(
            type = MediaType.IMAGE,
            showCommandPanel = false,
            showControls = true,
            useTouchZones = true,
            animatedContent = false,
        )

        assertFalse(binding.controlsOverlay.isVisible)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `first run hint waits and stays unmarked when playback error is visible`() {
        val file = MediaFile(
            name = "broken.mp4",
            path = "smb://host/broken.mp4",
            type = MediaType.VIDEO,
            size = 1L,
            createdDate = 0L,
        )
        val settingsRepository = mockk<SettingsRepository>(relaxed = true) {
            every { getSettings() } returns flowOf(AppSettings(showPlayerHintOnFirstRun = true))
            coEvery { isPlayerFirstRun() } returns true
            coEvery { isTouchZoneHintShown(any()) } returns false
        }
        val callback = mockk<PlayerUiStateCoordinator.Callback>(relaxed = true) {
            every { isActivityAlive() } returns true
            every { getCurrentFilePath() } returns file.path
            every { isSlideshowModeRequested() } returns false
            every { isTvExperience() } returns false
            every { isPlaybackErrorVisible() } returns true
            every { getLatestState() } returns PlayerViewModel.PlayerState(files = listOf(file))
        }
        val coordinator = PlayerUiStateCoordinator(
            binding = binding,
            settingsRepository = settingsRepository,
            coroutineScope = scope,
            callback = callback,
        )

        coordinator.updateUI(PlayerViewModel.PlayerState(files = listOf(file), showCommandPanel = false))
        scope.advanceTimeBy(HINT_WAIT_MS)
        scope.runCurrent()

        verify(exactly = 0) { callback.showTouchZoneHintOverlay(any()) }
        verify(exactly = 0) { callback.markHintTypeShown(any()) }
        coVerify(exactly = 0) { settingsRepository.setTouchZoneHintShown(any(), true) }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `first run hint shows and marks itself when no playback error is visible`() {
        val file = MediaFile(
            name = "ok.mp4",
            path = "/local/ok.mp4",
            type = MediaType.VIDEO,
            size = 1L,
            createdDate = 0L,
        )
        val settingsRepository = mockk<SettingsRepository>(relaxed = true) {
            every { getSettings() } returns flowOf(AppSettings(showPlayerHintOnFirstRun = true))
            coEvery { isPlayerFirstRun() } returns true
            coEvery { isTouchZoneHintShown(any()) } returns false
        }
        val callback = mockk<PlayerUiStateCoordinator.Callback>(relaxed = true) {
            every { isActivityAlive() } returns true
            every { getCurrentFilePath() } returns file.path
            every { isSlideshowModeRequested() } returns false
            every { isTvExperience() } returns false
            every { isPlaybackErrorVisible() } returns false
            every { getLatestState() } returns PlayerViewModel.PlayerState(files = listOf(file))
        }
        val coordinator = PlayerUiStateCoordinator(
            binding = binding,
            settingsRepository = settingsRepository,
            coroutineScope = scope,
            callback = callback,
        )

        coordinator.updateUI(PlayerViewModel.PlayerState(files = listOf(file), showCommandPanel = false))
        scope.advanceTimeBy(HINT_WAIT_MS)
        scope.runCurrent()

        verify(exactly = 1) { callback.showTouchZoneHintOverlay(any()) }
        verify(exactly = 1) { callback.markHintTypeShown(any()) }
        coVerify(exactly = 1) { settingsRepository.setTouchZoneHintShown(any(), true) }
    }

    @Test
    fun `video error overlay elevation exceeds first run hint overlay elevation`() {
        val errorElevation = binding.videoErrorOverlayContainer.root.elevation
        val hintElevation = binding.root.findViewById<View>(R.id.firstRunHintOverlay).elevation
        assertTrue(
            "Expected error elevation ($errorElevation) > hint elevation ($hintElevation)",
            errorElevation > hintElevation,
        )
    }

    @Test
    fun `video error overlay toggles details button and invokes callback`() {
        var capturedDetails: String? = null
        val controller = VideoPlaybackErrorOverlayController(
            overlayBinding = { binding.videoErrorOverlayContainer },
            onOpenExternal = {},
            onNextFile = {},
            onShowDetails = { _, _, details -> capturedDetails = details },
        )

        controller.show(
            reason = VideoPlaybackErrorReason.NETWORK_OR_IO,
            filePath = "smb://host/clip.mp4",
            isLocalFile = false,
            hasNextFile = true,
            technicalDetails = "Code: ERROR_CODE_IO_NETWORK_CONNECTION_FAILED (2001)",
        )
        assertTrue(binding.videoErrorOverlayContainer.btnVideoErrorDetails.isVisible)
        binding.videoErrorOverlayContainer.btnVideoErrorDetails.performClick()
        assertEquals("Code: ERROR_CODE_IO_NETWORK_CONNECTION_FAILED (2001)", capturedDetails)

        controller.show(
            reason = VideoPlaybackErrorReason.GENERIC,
            filePath = "smb://host/clip.mp4",
            isLocalFile = false,
            hasNextFile = false,
            technicalDetails = null,
        )
        assertFalse(binding.videoErrorOverlayContainer.btnVideoErrorDetails.isVisible)
    }

    @Test
    fun `video error overlay stays hidden in picture in picture and returns after it`() {
        var inPip = true
        val controller = VideoPlaybackErrorOverlayController(
            overlayBinding = { binding.videoErrorOverlayContainer },
            onOpenExternal = {},
            onNextFile = {},
            isInPictureInPicture = { inPip },
        )

        controller.show(
            reason = VideoPlaybackErrorReason.GENERIC,
            filePath = "smb://host/clip.mp4",
            isLocalFile = false,
            hasNextFile = true,
        )
        assertFalse(binding.videoErrorOverlayContainer.root.isVisible)

        inPip = false
        controller.rebind()
        assertTrue(binding.videoErrorOverlayContainer.root.isVisible)
    }

    @Test
    fun `video error overlay shows open external for remote unsupported video and hides for io`() {
        val controller = VideoPlaybackErrorOverlayController(
            overlayBinding = { binding.videoErrorOverlayContainer },
            onOpenExternal = {},
            onNextFile = {},
        )

        controller.show(
            reason = VideoPlaybackErrorReason.UNSUPPORTED_FORMAT,
            filePath = "sftp://host/camcorder/00001.MTS",
            isLocalFile = false,
            hasNextFile = true,
        )
        assertTrue(binding.videoErrorOverlayContainer.btnVideoErrorOpenExternal.isVisible)

        controller.show(
            reason = VideoPlaybackErrorReason.NETWORK_OR_IO,
            filePath = "sftp://host/camcorder/00001.MTS",
            isLocalFile = false,
            hasNextFile = true,
        )
        assertFalse(binding.videoErrorOverlayContainer.btnVideoErrorOpenExternal.isVisible)
    }

    @Test
    fun `image error overlay shows filename hides open external and resets title for video errors`() {
        var nextClicked = false
        val controller = VideoPlaybackErrorOverlayController(
            overlayBinding = { binding.videoErrorOverlayContainer },
            onOpenExternal = {},
            onNextFile = { nextClicked = true },
        )

        controller.showImageError(
            fileName = "broken.jpg",
            message = "This picture cannot be shown, the file may be damaged.",
            hasNextFile = true,
        )
        assertEquals("broken.jpg", binding.videoErrorOverlayContainer.tvVideoErrorTitle.text.toString())
        assertEquals(
            "This picture cannot be shown, the file may be damaged.",
            binding.videoErrorOverlayContainer.tvVideoErrorMessage.text.toString(),
        )
        assertFalse(binding.videoErrorOverlayContainer.btnVideoErrorOpenExternal.isVisible)
        assertTrue(binding.videoErrorOverlayContainer.btnVideoErrorNext.isVisible)
        binding.videoErrorOverlayContainer.btnVideoErrorNext.performClick()
        assertTrue(nextClicked)

        controller.show(
            reason = VideoPlaybackErrorReason.UNSUPPORTED_FORMAT,
            filePath = "smb://host/clip.mts",
            isLocalFile = false,
            hasNextFile = false,
        )
        assertEquals(
            binding.root.context.getString(R.string.player_video_error_title),
            binding.videoErrorOverlayContainer.tvVideoErrorTitle.text.toString(),
        )
    }

    @Test
    fun `PiP mode keeps controlsOverlay hidden even when showControls is true in fullscreen`() {
        render(
            type = MediaType.VIDEO,
            showCommandPanel = false,
            showControls = true,
            useTouchZones = false,
            animatedContent = false,
            inPipMode = true,
        )

        assertFalse(binding.controlsOverlay.isVisible)
    }

    companion object {
        private const val HINT_WAIT_MS = 600L
    }
}
