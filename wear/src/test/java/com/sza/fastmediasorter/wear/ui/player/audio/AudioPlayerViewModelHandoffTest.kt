package com.sza.fastmediasorter.wear.ui.player.audio

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.ContextCompat
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Metadata
import androidx.media3.common.Player
import androidx.media3.common.TrackGroup
import androidx.media3.common.Tracks
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.extractor.metadata.icy.IcyHeaders
import com.sza.fastmediasorter.wear.data.network.FakeWearNetworkChannelMonitor
import com.sza.fastmediasorter.wear.data.wear.WatchPlaybackCommandEvents
import com.sza.fastmediasorter.wear.domain.model.SOURCE_ID_STREAM
import com.sza.fastmediasorter.wear.domain.model.WearMediaFile
import com.sza.fastmediasorter.wear.domain.model.WearPlaybackCommand
import com.sza.fastmediasorter.wear.domain.playback.NetworkAudioCopy
import com.sza.fastmediasorter.wear.domain.playback.NetworkAudioCopyManager
import com.sza.fastmediasorter.wear.domain.playback.WearBackgroundSession
import com.sza.fastmediasorter.wear.domain.playback.WearBackgroundSessionState
import com.sza.fastmediasorter.wear.domain.playback.WearElapsedCarry
import com.sza.fastmediasorter.wear.domain.repository.PlaybackSetManager
import com.sza.fastmediasorter.wear.domain.repository.SelectedMediaManager
import com.sza.fastmediasorter.wear.domain.repository.WearPreferencesRepository
import com.sza.fastmediasorter.wear.service.WearPlaybackService
import com.sza.fastmediasorter.wear.service.helpers.WearHandedPlayer
import com.sza.fastmediasorter.wear.service.helpers.WearPlayerHandoff
import com.sza.fastmediasorter.wear.ui.player.common.PlayerFileOperationsManager
import com.sza.fastmediasorter.wear.ui.player.helpers.StreamPlaybackSessionFactory
import com.sza.fastmediasorter.wear.ui.player.helpers.StreamPlaybackSessionManager
import com.sza.fastmediasorter.wear.util.GrowingFile
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.runs
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import io.mockk.verifyOrder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * FMSAND-6161: verifies gapless ExoPlayer transfer invariants on AudioPlayerViewModel, including live elapsed carry,
 * ICY station restoration from Tracks, cached copy adoption order, withdrawn-offer cancellation, and remote stop.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AudioPlayerViewModelHandoffTest {

    private val dispatcher = StandardTestDispatcher()
    private val selectedMediaManager = SelectedMediaManager()
    private val playbackSetManager = PlaybackSetManager()
    private val playerHandoff = WearPlayerHandoff()
    private val backgroundSessionState = WearBackgroundSessionState()
    private val networkAudioCopies: NetworkAudioCopyManager = mockk(relaxed = true)
    private val initialPlayer: ExoPlayer = mockk(relaxed = true)
    private val silentPlayer: ExoPlayer = mockk(relaxed = true)
    private val session: StreamPlaybackSessionManager = mockk(relaxed = true) {
        every { prepare(any()) } returns true
    }
    private val sessionFactory: StreamPlaybackSessionFactory = mockk {
        every { create(any(), any()) } returns session
    }
    private val fileOperations: PlayerFileOperationsManager = mockk(relaxed = true) {
        every { operationResult } returns MutableStateFlow(null)
    }
    private val preferencesRepository: WearPreferencesRepository = mockk(relaxed = true) {
        every { backgroundPlaybackEnabled } returns flowOf(true)
        every { isShuffleEnabled } returns flowOf(false)
    }
    private val context: Context = mockk(relaxed = true)

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        mockkStatic(Uri::class)
        every { Uri.parse(any()) } returns mockk(relaxed = true)
        selectedMediaManager.selectFile(
            file = WearMediaFile(FILE_ID, "Jazz FM", mockk(relaxed = true), "audio/mpeg", 0L, 0L),
            isNetworkSource = true,
            streamUri = STREAM_URL,
            sourceId = SOURCE_ID_STREAM,
            isDirectStream = true
        )
    }

    @After
    fun tearDown() {
        unmockkStatic(Uri::class)
        Dispatchers.resetMain()
    }

    @Test
    fun `returning screen reclaims running player with continuous carry and ICY headers`() = runTest(dispatcher) {
        val headers = IcyHeaders(BITRATE_BPS, "Jazz", "Radio Jazz", null, false, C.LENGTH_UNSET)
        val format = Format.Builder().setSampleMimeType("audio/mpeg").setMetadata(Metadata(headers)).build()
        val group = Tracks.Group(TrackGroup(format), false, intArrayOf(C.FORMAT_HANDLED), booleanArrayOf(true))
        val running: ExoPlayer = mockk(relaxed = true) {
            every { isPlaying } returns true
            every { playWhenReady } returns true
            every { playbackState } returns Player.STATE_READY
            every { currentPosition } returns PLAYER_POS_MS
            every { mediaMetadata } returns MediaMetadata.EMPTY
            every { currentTracks } returns Tracks(listOf(group))
            every { audioFormat } returns null
        }
        backgroundSessionState.start(
            WearBackgroundSession(
                fileId = FILE_ID,
                mediaUri = STREAM_URL,
                streamMediaKind = "AUDIO",
                positionMs = PLAYER_POS_MS,
                isPlaying = true,
                elapsedCarry = WearElapsedCarry(CARRIED_MS)
            )
        )
        playerHandoff.register { WearHandedPlayer(running, PLAYER_POS_MS, WearElapsedCarry(CARRIED_MS)) }

        val viewModel = obtain(ViewModelStore())
        runCurrent()

        verify(exactly = 0) { running.prepare() }
        verify(exactly = 0) { running.setMediaItem(any()) }
        verify(exactly = 1) { initialPlayer.release() }
        assertTrue(viewModel.uiState.value.isPlaying)
        assertEquals(CARRIED_MS + PLAYER_POS_MS, viewModel.uiState.value.currentPositionMs)
        assertEquals("Radio Jazz", viewModel.uiState.value.station?.name)
        every { running.isPlaying } returns false
        runCurrent()
    }

    @Test
    fun `returning before service consumes offer withdraws player and cancels copy hand-over`() = runTest(dispatcher) {
        val copy = NetworkAudioCopy(GrowingFile(File("track.mp3")).apply { append(FIRST_BYTES) })
        val networkUri = mockk<Uri>(relaxed = true) {
            every { this@mockk.toString() } returns "sftp://host/track.mp3"
        }
        selectedMediaManager.selectFile(
            file = WearMediaFile(NETWORK_FILE_ID, "track.mp3", networkUri, "audio/mpeg", TRACK_SIZE, 0L),
            isNetworkSource = true,
            streamUri = "sftp://host/track.mp3",
            sourceId = "sftp-1",
            isDirectStream = false
        )
        every { networkAudioCopies.start(any()) } returns copy
        every { initialPlayer.isPlaying } returns true
        every { initialPlayer.playbackState } returns Player.STATE_READY
        every { initialPlayer.currentMediaItem } returns MediaItem.Builder().setUri(mockk<Uri>(relaxed = true)).build()
        mockkObject(WearPlaybackService.Companion)
        mockkStatic(ContextCompat::class)
        try {
            every {
                WearPlaybackService.startIntent(any(), any(), any(), any(), any(), any(), any())
            } returns mockk<Intent>(relaxed = true)
            every { ContextCompat.startForegroundService(any(), any()) } just runs

            val viewModel = obtain(ViewModelStore(), NETWORK_FILE_ID)
            runCurrent()
            viewModel.onHostStopped()
            viewModel.onHostStarted()
            runCurrent()

            verify(exactly = 1) { networkAudioCopies.handOver(copy) }
            verify(exactly = 1) { networkAudioCopies.cancelHandOver(copy) }
            verify(exactly = 1) { silentPlayer.release() }
            verify(exactly = 0) { initialPlayer.release() }
        } finally {
            // A player that still reports playing keeps the progress ticker alive, and runTest drains the
            // virtual clock until nothing is scheduled: without this the test never ends.
            every { initialPlayer.isPlaying } returns false
            unmockkStatic(ContextCompat::class)
            unmockkObject(WearPlaybackService.Companion)
        }
    }

    @Test
    fun `returning to cached network copy adopts copy before reclaiming player`() = runTest(dispatcher) {
        val copy = NetworkAudioCopy(GrowingFile(File("bg.mp3")))
        val running: ExoPlayer = mockk(relaxed = true) {
            every { isPlaying } returns true
            every { playWhenReady } returns true
            every { playbackState } returns Player.STATE_READY
            every { currentPosition } returns PLAYER_POS_MS
            every { mediaMetadata } returns MediaMetadata.EMPTY
            every { currentTracks } returns Tracks.EMPTY
        }
        val networkUri = mockk<Uri>(relaxed = true) {
            every { this@mockk.toString() } returns "sftp://host/bg.mp3"
        }
        selectedMediaManager.selectFile(
            file = WearMediaFile(NETWORK_FILE_ID, "bg.mp3", networkUri, "audio/mpeg", TRACK_SIZE, 0L),
            isNetworkSource = true,
            streamUri = "sftp://host/bg.mp3",
            sourceId = "sftp-1",
            isDirectStream = false
        )
        every { networkAudioCopies.claim(copy.mediaUri) } returns copy
        backgroundSessionState.start(
            WearBackgroundSession(
                fileId = NETWORK_FILE_ID,
                mediaUri = copy.mediaUri,
                streamMediaKind = null,
                positionMs = PLAYER_POS_MS,
                isPlaying = true,
                networkSourceId = "sftp-1"
            )
        )
        playerHandoff.register { WearHandedPlayer(running, PLAYER_POS_MS, null) }

        obtain(ViewModelStore(), NETWORK_FILE_ID)
        runCurrent()

        verifyOrder {
            networkAudioCopies.claim(copy.mediaUri)
            running.currentPosition
        }
        verify(exactly = 0) { running.prepare() }
        verify(exactly = 0) { running.setMediaItem(any()) }
        every { running.isPlaying } returns false
        runCurrent()
    }

    @Test
    fun `remote stop while handed off stops background service instead of silent player`() = runTest(dispatcher) {
        val stopIntent = mockk<Intent>()
        every { initialPlayer.isPlaying } returns true
        every { initialPlayer.currentMediaItem } returns MediaItem.Builder().setUri(mockk<Uri>(relaxed = true)).build()
        mockkObject(WearPlaybackService.Companion)
        mockkStatic(ContextCompat::class)
        try {
            every {
                WearPlaybackService.startIntent(any(), any(), any(), any(), any(), any(), any())
            } returns mockk<Intent>(relaxed = true)
            every { WearPlaybackService.stopIntent(context) } returns stopIntent
            every { ContextCompat.startForegroundService(any(), any()) } just runs

            val viewModel = obtain(ViewModelStore())
            advanceUntilIdle()
            viewModel.onHostStopped()
            backgroundSessionState.start(
                WearBackgroundSession(FILE_ID, STREAM_URL, "AUDIO", 0L, isPlaying = true)
            )
            WatchPlaybackCommandEvents.commandFlow.emit(WearPlaybackCommand.STOP)
            advanceUntilIdle()

            verify(exactly = 1) { context.stopService(stopIntent) }
            verify(exactly = 0) { silentPlayer.stop() }
        } finally {
            every { initialPlayer.isPlaying } returns false
            unmockkStatic(ContextCompat::class)
            unmockkObject(WearPlaybackService.Companion)
        }
    }

    private fun CoroutineScope.obtain(store: ViewModelStore, targetFileId: Long = FILE_ID): AudioPlayerViewModel {
        val applicationScope = this
        val factory = viewModelFactory {
            initializer {
                AudioPlayerViewModel(
                    mediaRepository = mockk(relaxed = true) { coEvery { getMediaFileById(any(), any()) } returns null },
                    selectedMediaManager = selectedMediaManager,
                    playbackSetManager = playbackSetManager,
                    networkAudioCopies = networkAudioCopies,
                    initialPlayer = initialPlayer,
                    playerProvider = { silentPlayer },
                    playerHandoff = playerHandoff,
                    publishPlaybackStateUseCase = mockk(relaxed = true),
                    context = context,
                    toggleFavoriteUseCase = mockk(relaxed = true),
                    toggleStreamPinUseCase = mockk(relaxed = true),
                    resolveAlbumArt = mockk(relaxed = true),
                    preferencesRepository = preferencesRepository,
                    streamPlaybackSessionFactory = sessionFactory,
                    nowPlayingRepository = mockk(relaxed = true),
                    backgroundSessionState = backgroundSessionState,
                    fileOperations = fileOperations,
                    castManager = mockk(relaxed = true),
                    walkBroadcastEndpoints = mockk(relaxed = true),
                    networkChannelMonitor = FakeWearNetworkChannelMonitor(),
                    applicationScope = applicationScope,
                    savedStateHandle = SavedStateHandle(mapOf("fileId" to targetFileId))
                )
            }
        }
        return ViewModelProvider(store, factory)[AudioPlayerViewModel::class.java]
    }

    private companion object {
        const val FILE_ID = 7L
        const val NETWORK_FILE_ID = 11L
        const val STREAM_URL = "https://radio.example/jazz.mp3"
        const val BITRATE_BPS = 128_000
        const val PLAYER_POS_MS = 5_000L
        const val CARRIED_MS = 60_000L
        const val FIRST_BYTES = 16
        const val TRACK_SIZE = 1_024L
    }
}
