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
import org.junit.Test

/** Manual Next/Previous moves through the list under REPEAT_ONE while auto-advance repeats. */
class PlayerNavigationCoordinatorRepeatOneTest {

    @Test
    fun `manual next advances and wraps while keeping repeat one mode`() = runTest {
        val state = repeatOneState(size = LIST_SIZE, current = 0)
        val coordinator = newCoordinator(backgroundScope, state)

        coordinator.nextFile(manual = true)
        assertEquals(1, state.value.currentIndex)
        assertEquals(PlaybackOrderMode.REPEAT_ONE, state.value.playbackOrderMode)

        coordinator.nextFile(manual = true)
        assertEquals(LAST_INDEX, state.value.currentIndex)
        assertEquals(PlaybackOrderMode.REPEAT_ONE, state.value.playbackOrderMode)

        coordinator.nextFile(manual = true)
        assertEquals(0, state.value.currentIndex)
        assertEquals(PlaybackOrderMode.REPEAT_ONE, state.value.playbackOrderMode)
    }

    @Test
    fun `manual previous retreats and wraps while keeping repeat one mode`() = runTest {
        val state = repeatOneState(size = LIST_SIZE, current = 0)
        val coordinator = newCoordinator(backgroundScope, state)

        coordinator.previousFile(manual = true)
        assertEquals(LAST_INDEX, state.value.currentIndex)
        assertEquals(PlaybackOrderMode.REPEAT_ONE, state.value.playbackOrderMode)

        coordinator.previousFile(manual = true)
        assertEquals(1, state.value.currentIndex)
        assertEquals(PlaybackOrderMode.REPEAT_ONE, state.value.playbackOrderMode)

        coordinator.previousFile(manual = true)
        assertEquals(0, state.value.currentIndex)
        assertEquals(PlaybackOrderMode.REPEAT_ONE, state.value.playbackOrderMode)
    }

    @Test
    fun `automatic next and previous stay on current item in repeat one`() = runTest {
        val state = repeatOneState(size = LIST_SIZE, current = 1)
        var saveResumeCalls = 0
        val coordinator = newCoordinator(backgroundScope, state) { saveResumeCalls++ }

        coordinator.nextFile(manual = false)
        assertEquals(1, state.value.currentIndex)
        assertEquals(1, saveResumeCalls)

        coordinator.nextFile(skipDocuments = true, manual = false)
        assertEquals(1, state.value.currentIndex)
        assertEquals(AUTO_SECOND_CALL, saveResumeCalls)

        coordinator.previousFile(manual = false)
        assertEquals(1, state.value.currentIndex)
        assertEquals(AUTO_THIRD_CALL, saveResumeCalls)
    }

    @Test
    fun `single file list stays on index zero for manual navigation`() = runTest {
        val state = repeatOneState(size = 1, current = 0)
        val coordinator = newCoordinator(backgroundScope, state)

        coordinator.nextFile(manual = true)
        assertEquals(0, state.value.currentIndex)

        coordinator.previousFile(manual = true)
        assertEquals(0, state.value.currentIndex)
    }

    private fun repeatOneState(size: Int, current: Int) = MutableStateFlow(
        PlayerViewModel.PlayerState(
            files = (0 until size).map { videoFile(it) },
            currentIndex = current,
            playbackOrderMode = PlaybackOrderMode.REPEAT_ONE,
        )
    )

    private fun newCoordinator(
        scope: CoroutineScope,
        state: MutableStateFlow<PlayerViewModel.PlayerState>,
        onSaveResumeState: () -> Unit = {},
    ) = PlayerNavigationCoordinator(
        scope = scope,
        resourceRepository = mockk<ResourceRepository>(relaxed = true),
        stateFlow = state,
        updateState = { transform -> state.value = transform(state.value) },
        saveResumeState = onSaveResumeState,
    )

    private fun videoFile(index: Int) = MediaFile(
        name = "vid$index.mp4",
        path = "/storage/test/vid$index.mp4",
        type = MediaType.VIDEO,
        size = 1L,
        createdDate = 0L,
    )

    private companion object {
        const val LIST_SIZE = 3
        const val LAST_INDEX = 2
        const val AUTO_SECOND_CALL = 2
        const val AUTO_THIRD_CALL = 3
    }
}
