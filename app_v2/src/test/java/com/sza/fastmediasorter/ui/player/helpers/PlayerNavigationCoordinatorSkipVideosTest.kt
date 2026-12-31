package com.sza.fastmediasorter.ui.player.helpers

import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.PlaybackOrderMode
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import com.sza.fastmediasorter.ui.player.PlayerViewModel
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Slideshow auto-advance skips VIDEO files when skipVideosInSlideshow is enabled. */
class PlayerNavigationCoordinatorSkipVideosTest {

    @Test
    fun `slideshow auto-advance skips videos and lands on next non-video`() = runTest {
        val state = MutableStateFlow(
            PlayerViewModel.PlayerState(
                files = listOf(imageFile(0), videoFile(1), videoFile(SECOND_INDEX), imageFile(THIRD_INDEX)),
                currentIndex = 0,
                isSlideShowActive = true,
                skipVideosInSlideshow = true,
            )
        )
        val coordinator = newCoordinator(backgroundScope, state)

        coordinator.nextFile(skipDocuments = true, manual = false)

        assertEquals(THIRD_INDEX, state.value.currentIndex)
    }

    @Test
    fun `manual next during slideshow still visits video files`() = runTest {
        val state = MutableStateFlow(
            PlayerViewModel.PlayerState(
                files = listOf(imageFile(0), videoFile(1), imageFile(SECOND_INDEX)),
                currentIndex = 0,
                isSlideShowActive = true,
                skipVideosInSlideshow = true,
            )
        )
        val coordinator = newCoordinator(backgroundScope, state)

        coordinator.nextFile(skipDocuments = false, manual = true)

        assertEquals(1, state.value.currentIndex)
    }

    @Test
    fun `auto-advance does not skip videos when option is disabled or slideshow is inactive`() = runTest {
        val disabledState = MutableStateFlow(
            PlayerViewModel.PlayerState(
                files = listOf(imageFile(0), videoFile(1), imageFile(SECOND_INDEX)),
                currentIndex = 0,
                isSlideShowActive = true,
                skipVideosInSlideshow = false,
            )
        )
        newCoordinator(backgroundScope, disabledState).nextFile(skipDocuments = true, manual = false)
        assertEquals(1, disabledState.value.currentIndex)

        val inactiveState = MutableStateFlow(
            PlayerViewModel.PlayerState(
                files = listOf(imageFile(0), videoFile(1), imageFile(SECOND_INDEX)),
                currentIndex = 0,
                isSlideShowActive = false,
                skipVideosInSlideshow = true,
            )
        )
        newCoordinator(backgroundScope, inactiveState).nextFile(skipDocuments = true, manual = false)
        assertEquals(1, inactiveState.value.currentIndex)
    }

    @Test
    fun `video-only list stays on current index without looping`() = runTest {
        val state = MutableStateFlow(
            PlayerViewModel.PlayerState(
                files = listOf(videoFile(0), videoFile(1)),
                currentIndex = 0,
                isSlideShowActive = true,
                skipVideosInSlideshow = true,
            )
        )
        val coordinator = newCoordinator(backgroundScope, state)

        coordinator.nextFile(skipDocuments = true, manual = false)

        assertEquals(0, state.value.currentIndex)
    }

    @Test
    fun `play through stops instead of wrapping past trailing videos`() = runTest {
        val events = mutableListOf<PlayerViewModel.PlayerEvent>()
        val state = MutableStateFlow(
            PlayerViewModel.PlayerState(
                files = listOf(imageFile(0), imageFile(1), videoFile(SECOND_INDEX)),
                currentIndex = 1,
                isSlideShowActive = true,
                skipVideosInSlideshow = true,
                playbackOrderMode = PlaybackOrderMode.PLAY_THROUGH,
            )
        )
        val coordinator = newCoordinator(backgroundScope, state) { events += it }

        coordinator.nextFile(skipDocuments = true, manual = false)

        assertEquals(1, state.value.currentIndex)
        assertTrue(events.contains(PlayerViewModel.PlayerEvent.StopPlayback))
    }

    private fun newCoordinator(
        scope: CoroutineScope,
        state: MutableStateFlow<PlayerViewModel.PlayerState>,
        onEvent: (PlayerViewModel.PlayerEvent) -> Unit = {},
    ) = PlayerNavigationCoordinator(
        scope = scope,
        resourceRepository = mockk<ResourceRepository>(relaxed = true),
        stateFlow = state,
        updateState = { transform -> state.value = transform(state.value) },
        saveResumeState = {},
        sendEvent = onEvent,
    )

    private fun imageFile(index: Int) = MediaFile(
        name = "img$index.jpg",
        path = "/storage/test/img$index.jpg",
        type = MediaType.IMAGE,
        size = 1L,
        createdDate = 0L,
    )

    private fun videoFile(index: Int) = MediaFile(
        name = "vid$index.mp4",
        path = "/storage/test/vid$index.mp4",
        type = MediaType.VIDEO,
        size = 1L,
        createdDate = 0L,
    )

    private companion object {
        const val SECOND_INDEX = 2
        const val THIRD_INDEX = 3
    }
}
