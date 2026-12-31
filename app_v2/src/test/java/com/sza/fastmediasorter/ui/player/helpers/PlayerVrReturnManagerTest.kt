package com.sza.fastmediasorter.ui.player.helpers

import android.content.Intent
import androidx.media3.common.C
import androidx.media3.exoplayer.ExoPlayer
import com.sza.fastmediasorter.core.xr.PlayerStateSnapshot
import com.sza.fastmediasorter.core.xr.VrLaunchInput
import com.sza.fastmediasorter.core.xr.VrLaunchPayloadHolder
import com.sza.fastmediasorter.core.xr.VrLaunchResult
import com.sza.fastmediasorter.core.xr.VrPanelReturnTarget
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.ui.player.PlayerActivity
import com.sza.fastmediasorter.ui.player.PlayerViewModel
import com.sza.fastmediasorter.ui.player.VideoPlayerManager
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

class PlayerVrReturnManagerTest {

    private val player = mockk<ExoPlayer>(relaxed = true)
    private val videoPlayerManager = mockk<VideoPlayerManager>()
    private val intent = mockk<Intent>(relaxed = true)
    private val activity = mockk<PlayerActivity>(relaxed = true)
    private val viewModel = mockk<PlayerViewModel>(relaxed = true)
    private val payloadHolder = VrLaunchPayloadHolder()
    private val state = MutableStateFlow(
        PlayerViewModel.PlayerState(files = listOf(video(FILM), video(NEIGHBOUR)), currentIndex = 0)
    )

    @Before
    fun setUp() {
        every { videoPlayerManager.getPlayer() } returns player
        every { activity.intent } returns intent
        every { activity._videoPlayerManager } returns videoPlayerManager
        every { viewModel.state } returns state
    }

    @Test
    fun `the reached position and volume are restored once the player is built`() {
        val manager = managerFor(VrLaunchResult.CompletedNormally, positionMs = 90_000L)

        manager.onCurrentFile(FILM)
        manager.onVideoPlayerBuilt()
        manager.onVideoPlayerBuilt()

        verify(exactly = 1) { player.seekTo(90_000L) }
        verify(exactly = 1) { player.volume = 0.4f }
    }

    @Test
    fun `a live source is rejoined without a seek`() {
        val manager = managerFor(VrLaunchResult.CompletedNormally, positionMs = C.TIME_UNSET)

        manager.onVideoPlayerBuilt()

        verify(exactly = 0) { player.seekTo(any<Long>()) }
        verify(exactly = 1) { player.volume = 0.4f }
    }

    @Test
    fun `another file built first does not take the position`() {
        val manager = managerFor(VrLaunchResult.CompletedNormally, positionMs = 90_000L)

        state.value = state.value.copy(currentIndex = 1)
        manager.onVideoPlayerBuilt()
        verify(exactly = 0) { player.seekTo(any<Long>()) }

        state.value = state.value.copy(currentIndex = 0)
        manager.onVideoPlayerBuilt()
        verify(exactly = 1) { player.seekTo(90_000L) }
    }

    @Test
    fun `leaving the returned file ends the restore`() {
        val manager = managerFor(VrLaunchResult.CompletedNormally, positionMs = 90_000L)

        manager.onCurrentFile(FILM)
        manager.onCurrentFile(NEIGHBOUR)
        manager.onCurrentFile(FILM)
        manager.onVideoPlayerBuilt()

        verify(exactly = 0) { player.seekTo(any<Long>()) }
    }

    @Test
    fun `a failed session has no position to restore`() {
        val manager = managerFor(VrLaunchResult.Crashed("native"), positionMs = 90_000L)

        manager.onVideoPlayerBuilt()

        verify(exactly = 0) { player.seekTo(any<Long>()) }
    }

    @Test
    fun `the return payload is taken only once`() {
        managerFor(VrLaunchResult.CompletedNormally, positionMs = 90_000L)

        assertNull(payloadHolder.peek<Any>(intent.getStringExtra(VrLaunchInput.EXTRA_LAUNCH_RESULT_TOKEN)))
        assertNull(payloadHolder.peek<Any>(intent.getStringExtra(VrLaunchInput.EXTRA_RETURN_TARGET_TOKEN)))
        verify(exactly = 1) { intent.removeExtra(VrLaunchInput.EXTRA_RETURN_TARGET_TOKEN) }
    }

    @Test
    fun `scaling about the focal point puts the picture centre where it was`() {
        val fittedCenter = 540f
        val reachedCenter = 300f
        val scale = 2.5f

        val focal = PlayerVrReturnManager.zoomFocalFor(reachedCenter, fittedCenter, scale)

        assertEquals(reachedCenter, scale * fittedCenter + focal * (1f - scale), 0.01f)
    }

    private fun managerFor(result: VrLaunchResult, positionMs: Long): PlayerVrReturnManager {
        val target: VrPanelReturnTarget = VrPanelReturnTarget.Player(
            resourceId = 7L,
            windowId = "window",
            sourceFilePath = FILM,
            playlistIndex = 0,
            resumeIsPlaying = true,
            resumeSlideshowEnabled = false,
            snapshot = PlayerStateSnapshot(videoPositionMs = positionMs, videoVolume = 0.4f),
        )
        val resultToken = payloadHolder.put(result)
        val targetToken = payloadHolder.put(target)
        every { intent.getStringExtra(VrLaunchInput.EXTRA_LAUNCH_RESULT_TOKEN) } returns resultToken
        every { intent.getStringExtra(VrLaunchInput.EXTRA_RETURN_TARGET_TOKEN) } returns targetToken
        return PlayerVrReturnManager(activity, viewModel, payloadHolder, onRetry = {})
            .also { it.consumeReturnIntent() }
    }

    private fun video(path: String) = MediaFile(
        name = path.substringAfterLast('/'),
        path = path,
        type = MediaType.VIDEO,
        size = 1L,
        createdDate = 0L,
    )

    private companion object {
        const val FILM = "/storage/emulated/0/Movies/film.mp4"
        const val NEIGHBOUR = "/storage/emulated/0/Movies/next.mp4"
    }
}
