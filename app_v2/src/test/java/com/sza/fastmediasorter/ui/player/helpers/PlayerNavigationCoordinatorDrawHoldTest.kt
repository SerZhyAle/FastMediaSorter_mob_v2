package com.sza.fastmediasorter.ui.player.helpers

import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.PlaybackOrderMode
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import com.sza.fastmediasorter.ui.player.PlayerViewModel
import com.sza.fastmediasorter.ui.player.state.PlayerImageEditMode
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** S5154: no caller, the slideshow timer included, moves the index while the draw editor is open. */
class PlayerNavigationCoordinatorDrawHoldTest {

    @Test
    fun `an open draw editor holds next, previous and jump`() = runTest {
        val state = playerState(PlayerImageEditMode.DRAW)
        val coordinator = newCoordinator(backgroundScope, state)

        coordinator.nextFile()
        coordinator.nextFile(skipDocuments = true)
        coordinator.previousFile(manual = true)
        coordinator.jumpToIndex(LAST, manual = true)

        assertEquals(START, state.value.currentIndex)
    }

    @Test
    fun `closing the editor releases navigation`() = runTest {
        val state = playerState(PlayerImageEditMode.DRAW)
        val coordinator = newCoordinator(backgroundScope, state)
        state.value = state.value.copy(imageEditMode = PlayerImageEditMode.NONE)

        coordinator.nextFile()
        assertEquals(START + 1, state.value.currentIndex)
        coordinator.previousFile()
        assertEquals(START, state.value.currentIndex)
        coordinator.jumpToIndex(LAST)
        assertEquals(LAST, state.value.currentIndex)
    }

    private fun playerState(mode: PlayerImageEditMode) = MutableStateFlow(
        PlayerViewModel.PlayerState(
            files = (0..LAST).map { mediaFile(it) },
            currentIndex = START,
            playbackOrderMode = PlaybackOrderMode.LOOP_LIST,
            imageEditMode = mode,
        )
    )

    private fun newCoordinator(scope: CoroutineScope, state: MutableStateFlow<PlayerViewModel.PlayerState>) =
        PlayerNavigationCoordinator(
            scope = scope,
            resourceRepository = mockk<ResourceRepository>(relaxed = true),
            stateFlow = state,
            updateState = { transform -> state.value = transform(state.value) },
            saveResumeState = {}
        )

    private fun mediaFile(index: Int) = MediaFile(
        name = "img$index.jpg",
        path = "/storage/test/img$index.jpg",
        type = MediaType.IMAGE,
        size = 1L,
        createdDate = 0L
    )

    private companion object {
        const val START = 1
        const val LAST = 3
    }
}
