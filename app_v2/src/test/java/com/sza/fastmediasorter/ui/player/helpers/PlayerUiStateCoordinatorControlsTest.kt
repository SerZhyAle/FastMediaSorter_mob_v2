package com.sza.fastmediasorter.ui.player.helpers

import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import androidx.core.view.isVisible
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.ActivityPlayerUnifiedBinding
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.ui.player.PlayerViewModel
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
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
}
