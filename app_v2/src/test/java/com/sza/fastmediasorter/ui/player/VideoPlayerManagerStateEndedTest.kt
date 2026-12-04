package com.sza.fastmediasorter.ui.player

import android.os.Looper
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.repository.PlaybackPositionRepository
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.stats.StatsEvent
import com.sza.fastmediasorter.domain.stats.StatsSink
import com.sza.fastmediasorter.domain.stats.ViewKind
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

/**
 * S0029: ExoPlayer.STATE_ENDED must clear the saved position via
 * [PlaybackPositionRepository.markPlaybackCompleted] exactly once per file.
 *
 * Strategic-criterion case: 30 s file with last-known position 28 s → STATE_ENDED →
 * `markPlaybackCompleted("..", "playback-completed")` is called once.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VideoPlayerManagerStateEndedTest {

    private val testDispatcher = StandardTestDispatcher()

    private lateinit var mockRepo: PlaybackPositionRepository
    private lateinit var mockSettings: SettingsRepository
    private lateinit var mockStatsSink: StatsSink
    private lateinit var manager: VideoPlayerManager

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        mockRepo = mockk(relaxed = true)
        mockSettings = mockk<SettingsRepository>(relaxed = true).also {
            every { it.getSettings() } returns flowOf(AppSettings())
        }
        mockStatsSink = mockk(relaxed = true)
        manager = VideoPlayerManager(
            hostDependencies = VideoPlayerHostDependencies(
                context = RuntimeEnvironment.getApplication(),
                lifecycle = mockk(relaxed = true),
                playerCallback = mockk(relaxed = true),
                panelStereoSingleEyeNotifier = mockk(relaxed = true),
                memoryProbe = mockk(relaxed = true),
                memoryProfileCoordinator = mockk(relaxed = true),
                decoderFailureTracker = mockk(relaxed = true),
                remoteSourceGate = mockk(relaxed = true),
                statsSink = mockStatsSink,
                streamProtocolSupport = mockk(relaxed = true),
            ),
            networkDependencies = VideoPlayerNetworkDependencies(
                credentialsRepository = dagger.Lazy { mockk(relaxed = true) },
                smbClient = dagger.Lazy { mockk(relaxed = true) },
                sftpClient = dagger.Lazy { mockk(relaxed = true) },
                endpointResolver = mockk(relaxed = true),
                ftpClient = dagger.Lazy { mockk(relaxed = true) },
                googleDriveClient = dagger.Lazy { mockk(relaxed = true) },
                oneDriveClient = dagger.Lazy { mockk(relaxed = true) },
                dropboxClient = dagger.Lazy { mockk(relaxed = true) },
            ),
            storeDependencies = VideoPlayerStoreDependencies(
                playbackPositionRepository = mockRepo,
                settingsRepository = mockSettings,
                streamTrackPreferenceUseCase = mockk(relaxed = true),
            ),
        )
    }

    @After
    fun tearDown() {
        if (::manager.isInitialized) {
            manager.releasePlayer()
        }
        Dispatchers.resetMain()
    }

    @Test
    fun `STATE_ENDED for 30s file at 28s triggers markPlaybackCompleted exactly once`() = runTest {
        manager.currentFilePath = "smb://server/short_30s.mp4"

        manager.playerListener.onPlaybackStateChanged(Player.STATE_ENDED)
        advanceUntilIdle()

        coVerify(exactly = 1) {
            mockRepo.markPlaybackCompleted("smb://server/short_30s.mp4", "playback-completed")
        }
    }

    @Test
    fun `repeated STATE_ENDED for the same file calls markPlaybackCompleted only once`() = runTest {
        manager.currentFilePath = "smb://server/short_30s.mp4"

        manager.playerListener.onPlaybackStateChanged(Player.STATE_ENDED)
        manager.playerListener.onPlaybackStateChanged(Player.STATE_ENDED)
        manager.playerListener.onPlaybackStateChanged(Player.STATE_ENDED)
        advanceUntilIdle()

        coVerify(exactly = 1) {
            mockRepo.markPlaybackCompleted(any(), "playback-completed")
        }
    }

    @Test
    fun `STATE_ENDED with null currentFilePath is a no-op`() = runTest {
        manager.currentFilePath = null

        manager.playerListener.onPlaybackStateChanged(Player.STATE_ENDED)
        advanceUntilIdle()

        coVerify(exactly = 0) {
            mockRepo.markPlaybackCompleted(any(), any())
        }
    }

    // Setting the player attaches the frame stepper, whose handler needs a real looper: a relaxed mock answers one
    // without a message queue, and the release in tearDown then fails on it.
    private fun relaxedPlayer(): ExoPlayer = mockk(relaxed = true) {
        every { applicationLooper } returns Looper.getMainLooper()
    }

    @Test
    fun `STATE_READY without isPlaying does not start watch clock`() {
        manager.exoPlayer = relaxedPlayer()

        manager.playerListener.onPlaybackStateChanged(Player.STATE_READY)
        assertEquals(0L, manager.watchClockStartMs)

        ShadowSystemClock.advanceBy(Duration.ofMillis(PLAYBACK_PAUSE_MS))
        manager.flushWatchClock()

        verify(exactly = 0) {
            mockStatsSink.record(any<StatsEvent.PlaybackTime>())
        }
    }

    @Test
    fun `onIsPlayingChanged counts only active playback and excludes paused duration`() {
        manager.exoPlayer = relaxedPlayer()

        manager.playerListener.onIsPlayingChanged(true)
        ShadowSystemClock.advanceBy(Duration.ofMillis(PLAYBACK_FIRST_MS))
        manager.playerListener.onIsPlayingChanged(false)

        // Paused interval must not accrue into video watch time.
        ShadowSystemClock.advanceBy(Duration.ofMillis(PLAYBACK_PAUSE_MS))

        manager.playerListener.onIsPlayingChanged(true)
        ShadowSystemClock.advanceBy(Duration.ofMillis(PLAYBACK_SECOND_MS))
        manager.playerListener.onIsPlayingChanged(false)

        verify(exactly = 1) {
            mockStatsSink.record(StatsEvent.PlaybackTime(ViewKind.VIDEO, PLAYBACK_FIRST_MS))
        }
        verify(exactly = 1) {
            mockStatsSink.record(StatsEvent.PlaybackTime(ViewKind.VIDEO, PLAYBACK_SECOND_MS))
        }
        verify(exactly = 2) {
            mockStatsSink.record(any<StatsEvent.PlaybackTime>())
        }
    }

    private companion object {
        const val PLAYBACK_FIRST_MS = 5_000L
        const val PLAYBACK_SECOND_MS = 3_000L
        const val PLAYBACK_PAUSE_MS = 30_000L
    }
}
