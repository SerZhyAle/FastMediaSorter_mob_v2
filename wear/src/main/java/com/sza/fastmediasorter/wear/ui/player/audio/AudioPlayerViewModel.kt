package com.sza.fastmediasorter.wear.ui.player.audio

import android.content.Context
import android.net.Uri
import androidx.core.content.ContextCompat
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.C
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Metadata
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.extractor.metadata.icy.IcyHeaders
import com.sza.fastmediasorter.wear.R
import com.sza.fastmediasorter.wear.data.wear.WatchPlaybackCommandEvents
import com.sza.fastmediasorter.wear.di.ApplicationScope
import com.sza.fastmediasorter.wear.domain.model.FAVORITE_ITEM_KIND_STREAM
import com.sza.fastmediasorter.wear.domain.model.MediaType
import com.sza.fastmediasorter.wear.domain.model.SOURCE_ID_STREAM
import com.sza.fastmediasorter.wear.domain.model.SOURCE_ID_VOICE_NOTE
import com.sza.fastmediasorter.wear.domain.model.WearCastMediaType
import com.sza.fastmediasorter.wear.domain.model.WearFavoriteRecord
import com.sza.fastmediasorter.wear.domain.model.WearMediaFile
import com.sza.fastmediasorter.wear.domain.model.WearPlaybackCommand
import com.sza.fastmediasorter.wear.domain.model.WearPlaybackMode
import com.sza.fastmediasorter.wear.domain.model.displayName
import com.sza.fastmediasorter.wear.domain.model.normalizeWearStreamUrl
import com.sza.fastmediasorter.wear.domain.playback.HostStopAction
import com.sza.fastmediasorter.wear.domain.playback.NetworkAudioCopy
import com.sza.fastmediasorter.wear.domain.playback.NetworkAudioCopyManager
import com.sza.fastmediasorter.wear.domain.playback.WEAR_PLAYBACK_STALL_TIMEOUT_MS
import com.sza.fastmediasorter.wear.domain.playback.WearBackgroundPlaybackPolicy
import com.sza.fastmediasorter.wear.domain.playback.WearBackgroundSession
import com.sza.fastmediasorter.wear.domain.playback.WearBackgroundSessionState
import com.sza.fastmediasorter.wear.domain.playback.WearElapsedCarry
import com.sza.fastmediasorter.wear.domain.playback.WearPlaybackStallPolicy
import com.sza.fastmediasorter.wear.domain.playback.WearPlaybackStallWatchdog
import com.sza.fastmediasorter.wear.domain.playback.WearStationInfo
import com.sza.fastmediasorter.wear.domain.playback.WearStreamFailure
import com.sza.fastmediasorter.wear.domain.repository.PlaybackSetManager
import com.sza.fastmediasorter.wear.domain.repository.SelectedMedia
import com.sza.fastmediasorter.wear.domain.repository.SelectedMediaManager
import com.sza.fastmediasorter.wear.domain.repository.WearMediaRepository
import com.sza.fastmediasorter.wear.domain.repository.WearNetworkChannelMonitor
import com.sza.fastmediasorter.wear.domain.repository.WearNowPlayingRepository
import com.sza.fastmediasorter.wear.domain.repository.WearPreferencesRepository
import com.sza.fastmediasorter.wear.domain.usecase.ClassifyWearStreamMediaKindUseCase
import com.sza.fastmediasorter.wear.domain.usecase.PublishPlaybackStateUseCase
import com.sza.fastmediasorter.wear.domain.usecase.ResolveAlbumArtUseCase
import com.sza.fastmediasorter.wear.domain.usecase.ToggleFavoriteUseCase
import com.sza.fastmediasorter.wear.domain.usecase.WalkWearBroadcastEndpointsUseCase
import com.sza.fastmediasorter.wear.service.WearPlaybackService
import com.sza.fastmediasorter.wear.service.helpers.WearHandedPlayer
import com.sza.fastmediasorter.wear.service.helpers.WearPlayerHandoff
import com.sza.fastmediasorter.wear.ui.player.common.NOW_PLAYING_AUDIO_MIME
import com.sza.fastmediasorter.wear.ui.player.common.PlaybackProgressTicker
import com.sza.fastmediasorter.wear.ui.player.common.PlayerCastManager
import com.sza.fastmediasorter.wear.ui.player.common.PlayerVolumeController
import com.sza.fastmediasorter.wear.ui.player.common.backwardSeekTarget
import com.sza.fastmediasorter.wear.ui.player.common.forwardSeekTarget
import com.sza.fastmediasorter.wear.ui.player.common.icyHeaders
import com.sza.fastmediasorter.wear.ui.player.common.jumpToLive
import com.sza.fastmediasorter.wear.ui.player.common.resolveFavoriteIdentity
import com.sza.fastmediasorter.wear.ui.player.common.resolveNowPlayingFileTarget
import com.sza.fastmediasorter.wear.ui.player.common.streamFailure
import com.sza.fastmediasorter.wear.ui.player.common.togglePlayPause
import com.sza.fastmediasorter.wear.ui.player.common.wearPlaybackStatePayload
import com.sza.fastmediasorter.wear.ui.player.helpers.BroadcastEndpointWalkManager
import com.sza.fastmediasorter.wear.ui.player.helpers.NetworkAudioTrackManager
import com.sza.fastmediasorter.wear.ui.player.helpers.StreamPlaybackSessionFactory
import com.sza.fastmediasorter.wear.ui.player.helpers.StreamPlaybackSessionManager
import com.sza.fastmediasorter.wear.ui.player.helpers.nextNetworkAudioPrefetchSelection
import com.sza.fastmediasorter.wear.ui.player.helpers.toPlayerItem
import com.sza.fastmediasorter.wear.ui.player.helpers.toPlayerMetadata
import com.sza.fastmediasorter.wear.util.MediaMimeTypes
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Provider

/** S3099: ICY and `Format` both state a bitrate in bits per second; the glass shows kbps. */
private const val BITS_PER_KILOBIT = 1000

/**
 * ViewModel for the audio player screen.
 * Manages ExoPlayer instance and playback state.
 */
// S1701: the tenth injected dependency crosses detekt's threshold. Bundling collaborators behind a
// holder would hide the graph Hilt actually builds, which is the same trade PlayerViewModel took.
@Suppress("LongParameterList")
@HiltViewModel
class AudioPlayerViewModel @Inject constructor(
    private val mediaRepository: WearMediaRepository,
    private val selectedMediaManager: SelectedMediaManager,
    private val playbackSetManager: PlaybackSetManager,
    private val networkAudioCopies: NetworkAudioCopyManager,
    initialPlayer: ExoPlayer,
    private val playerProvider: Provider<ExoPlayer>,
    private val playerHandoff: WearPlayerHandoff,
    private val publishPlaybackStateUseCase: PublishPlaybackStateUseCase,
    @ApplicationContext private val context: Context,
    private val toggleFavoriteUseCase: ToggleFavoriteUseCase,
    private val toggleStreamPinUseCase: com.sza.fastmediasorter.wear.domain.usecase.ToggleStreamPinUseCase,
    private val resolveAlbumArt: ResolveAlbumArtUseCase,
    private val preferencesRepository: WearPreferencesRepository,
    private val streamPlaybackSessionFactory: StreamPlaybackSessionFactory,
    private val nowPlayingRepository: WearNowPlayingRepository,
    private val backgroundSessionState: WearBackgroundSessionState,
    val fileOperations: com.sza.fastmediasorter.wear.ui.player.common.PlayerFileOperationsManager,
    val castManager: PlayerCastManager,
    private val walkBroadcastEndpoints: WalkWearBroadcastEndpointsUseCase,
    private val networkChannelMonitor: WearNetworkChannelMonitor,
    @ApplicationScope private val applicationScope: CoroutineScope,
    savedStateHandle: SavedStateHandle
) : ViewModel() {

    /**
     * FMSAND-6161: the player this screen owns right now. A running one leaves for the background service and comes
     * back through [playerHandoff], so nothing may keep a reference of its own across a hand-off.
     */
    private var exoPlayer: ExoPlayer = initialPlayer

    /**
     * Set once the background service accepted the sound. From then on the service owns the now-playing
     * flag and clears it in its own onDestroy, so a clear from this screen would report silence while
     * the watch is still playing.
     */
    private var playbackHandedOff = false

    private val _uiState = MutableStateFlow(AudioPlayerUiState())
    val uiState: StateFlow<AudioPlayerUiState> = _uiState.asStateFlow()

    private val _isFavorite = MutableStateFlow(false)
    val isFavorite: StateFlow<Boolean> = _isFavorite.asStateFlow()

    private val _isPinned = MutableStateFlow(false)
    val isPinned: StateFlow<Boolean> = _isPinned.asStateFlow()

    private val fileId: Long = savedStateHandle.get<Long>("fileId") ?: -1L

    /** FMSAND-6099: listening time of a live source heard before this player item; null for a seekable one. */
    private var elapsedCarry: WearElapsedCarry? = null

    private val onProgressPosition: (Long) -> Unit = { position ->
        _uiState.update { it.copy(currentPositionMs = elapsedCarry?.elapsedAt(position) ?: position) }
    }

    private var progressTicker = createAudioProgressTicker(viewModelScope, initialPlayer, onProgressPosition)

    private val volumeController = PlayerVolumeController(
        scope = viewModelScope,
        context = context,
        onReadout = { level, max ->
            _uiState.update { it.copy(volumeLevel = level, volumeMax = max, isVolumeVisible = true) }
        },
        onHidden = { _uiState.update { it.copy(isVolumeVisible = false) } },
        onQuietReadout = { level, max ->
            _uiState.update { it.copy(volumeLevel = level, volumeMax = max) }
        }
    )

    /**
     * S1683: the selection this screen was opened with, kept only when it is a network one, so paging
     * re-enters the download path with the same source id instead of a bare uri.
     */
    private var networkSelection: SelectedMedia? = null

    /**
     * The one file load in flight. Two quick page turns used to start two downloads, and the older one
     * finishing last put its track into the player under the newer track's title.
     */
    private var loadJob: Job? = null

    /** S4471, FMSAND-4490: the network track that plays while it is copied, and the next one fetched ahead. */
    private val networkTrack = NetworkAudioTrackManager(networkAudioCopies)

    /**
     * S2166: read once into a field because [onHostStopped] runs on the lifecycle edge and cannot
     * suspend to ask the store what the setting says at the moment the host is already stopping.
     */
    private var backgroundPlaybackEnabled: Boolean = false

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            _uiState.update { it.copy(isPlaying = isPlaying) }
            if (isPlaying) {
                progressTicker.start()
                streamPlaybackSession.withWideChannel()
            } else {
                progressTicker.stop()
            }
            publishPlaybackState()
            updateStallWatch()
        }

        /**
         * S2849: the edge a stalled session is left on. A player that is paused while already silent
         * changes neither `isPlaying` nor the playback state, so without this callback the watchdog
         * armed by the stall would still be counting down over a session that is already settled -
         * including the pause that hands the sound to the background service.
         */
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            _uiState.update { it.copy(isPlaybackRequested = playWhenReady) }
            updateStallWatch()
        }

        override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
            val title = mediaMetadata.title?.toString()?.takeIf { it.isNotBlank() }
            val artist = mediaMetadata.artist?.toString()?.takeIf { it.isNotBlank() }
            if (title != null || artist != null) {
                _uiState.update { state ->
                    state.copy(
                        trackTitle = title ?: state.trackTitle,
                        artistName = artist ?: state.artistName
                    )
                }
            }
        }

        /**
         * S3099: the ICY headers a station sends with the stream - its name, genre and declared
         * bitrate. They arrive once, at the head of the stream, and never again.
         */
        override fun onMetadata(metadata: Metadata) {
            val headers = (0 until metadata.length())
                .map(metadata::get)
                .filterIsInstance<IcyHeaders>()
                .firstOrNull() ?: return
            applyIcyHeaders(_uiState, headers)
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            when (playbackState) {
                Player.STATE_READY -> {
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            isFetchingFile = false,
                            durationMs = exoPlayer.duration.coerceAtLeast(0)
                        )
                    }
                    refreshStationFormat(exoPlayer, _uiState)
                    publishPlaybackState()
                    networkSelection?.broadcastRoute?.let {
                        playedBroadcastId = it.record.broadcastId
                        broadcastWalk.markPlayed()
                    }
                }
                Player.STATE_ENDED -> {
                    // S1837: a finished track advances through the set's own rule, so auto-advance
                    // and the NEXT button can never disagree about what follows. That rule wraps
                    // past the last file (S1683 section 6.5, owner ruling 2026-08-15), which is also
                    // what makes the shuffle order of S1701 audible without pressing anything.
                    // A set of one is excluded deliberately: it has nowhere to advance to, and
                    // restarting the only track is exactly the endless loop S0902 removed below.
                    val setSize = playbackSetManager.currentSet.value?.files?.size ?: 0
                    if (networkSelection?.isDirectStream == true) {
                        // S4473: a live source has no last second to finish on - its end is the producer
                        // stopping, and moving on to another station or rewinding to 0:00 would hide that.
                        showStreamFailure(WearStreamFailure.ENDED)
                    } else if (_uiState.value.playbackMode == WearPlaybackMode.LOOP) {
                        exoPlayer.seekTo(0)
                        exoPlayer.play()
                    } else if (setSize > 1) {
                        skipToNext()
                    } else {
                        streamPlaybackSession.stop()
                        _uiState.update { it.copy(isPlaying = false, isFetchingFile = false, currentPositionMs = 0) }
                        // S0902: pause before seeking - playWhenReady stays true otherwise and the
                        // track auto-restarts from 0, looping indefinitely (mirrors VideoPlayerViewModel).
                        exoPlayer.pause()
                        exoPlayer.seekTo(0)
                        publishPlaybackState()
                    }
                }
                Player.STATE_BUFFERING -> {
                    _uiState.update { it.copy(isLoading = true) }
                }
                Player.STATE_IDLE -> streamPlaybackSession.stop()
                else -> {}
            }
            updateStallWatch()
        }

        override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
            streamPlaybackSession.stop()
            Timber.w(error, "AudioPlayerViewModel: playback error %s", error.errorCodeName)
            if (selectedMediaManager.getSelectedFileById(fileId)?.sourceId == SOURCE_ID_VOICE_NOTE) {
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        error = context.getString(R.string.wear_voice_note_unavailable)
                    )
                }
            } else {
                // S4473: this callback used to be silent for everything but a voice note, which left an
                // idle player drawn as a paused one - 0:00 and a Play button that could not restart it.
                // S4610: a broadcast first walks on to its next endpoint; only an exhausted walk reaches the
                // screen. A host that is not visible keeps the failure, as a stream handed off would.
                val route = networkSelection?.broadcastRoute
                if (route != null && isHostVisible) {
                    loadJob?.cancel()
                    broadcastWalk.walk(
                        route,
                        fromTop = false,
                        failure = error.streamFailure(),
                        afterPlay = playedBroadcastId == route.record.broadcastId,
                    )
                } else {
                    showStreamFailure(error.streamFailure())
                }
            }
        }
    }

    /**
     * S4473: puts the source's failure or its producer's end on the screen and settles the session
     * under it. Pausing is what releases the display hold, which follows `playWhenReady`.
     */
    private fun showStreamFailure(failure: WearStreamFailure) {
        playedBroadcastId = null
        exoPlayer.pause()
        streamPlaybackSession.stop()
        // FMSAND-4490: Retry starts a copy of its own, so nothing of the broken one is worth keeping.
        networkTrack.closeCurrent()
        _uiState.update { it.withStreamFailure(failure) }
        publishPlaybackState()
    }

    /** S4610: whether the screen is in front; a walk swaps the player's endpoint only under a visible screen. */
    private var isHostVisible = true

    /**
     * DEVICE-EXCHANGE item DY: the broadcast that reached READY since its failure screen was last shown. Only a walk
     * after a broadcast that played asks the after-end reconnect; one that never sounded is merely unreachable.
     */
    private var playedBroadcastId: String? = null

    private val broadcastWalk = BroadcastEndpointWalkManager(
        scope = viewModelScope,
        walkEndpoints = walkBroadcastEndpoints,
        networkChannel = networkChannelMonitor.channel,
        // Only a broadcast that is meant to sound, under a visible screen, and not already on its failure screen.
        reconnectRoute = {
            val playing = exoPlayer.playWhenReady && _uiState.value.streamFailure == null
            networkSelection?.broadcastRoute?.takeIf { playing && isHostVisible }
        },
        onMoved = { next ->
            networkSelection?.copy(streamUri = next.url, broadcastRoute = next.route)?.let { moved ->
                networkSelection = moved
                exoPlayer.stop()
                exoPlayer.clearMediaItems()
                loadNetworkAudio(moved)
            }
        },
        onExhausted = ::showStreamFailure,
    )

    private val streamPlaybackSession = streamPlaybackSessionFactory.create(
        scope = viewModelScope,
        onChannelReason = { reason -> _uiState.update { it.copy(channelReason = reason) } }
    )

    /**
     * S2849: the screen's own copy of the guard S2848 gave the background service. This screen is
     * spared the overnight drain by the pause on ON_STOP (S0902), which the screen-off mode suppresses
     * by holding the display awake - so behind that sheet a stream that stops answering has exactly
     * the service's problem, with a lit screen on top of it.
     */
    private val stallWatchdog = WearPlaybackStallWatchdog(
        scope = viewModelScope,
        stallTimeoutMs = WEAR_PLAYBACK_STALL_TIMEOUT_MS,
        progressMark = { networkTrack.copiedBytes },
        onStalled = { onPlaybackStalled() }
    )

    init {
        Timber.d("AudioPlayerViewModel initialized with fileId: $fileId")
        exoPlayer.addListener(playerListener)

        castManager.bind(viewModelScope)
        val currentFileFlow = MutableStateFlow<WearMediaFile?>(null)
        fileOperations.bind(
            scope = viewModelScope,
            currentFile = currentFileFlow,
            isNetworkSource = { networkSelection != null },
            networkSourceId = { networkSelection?.sourceId }
        )
        viewModelScope.launch {
            _uiState.collect { state ->
                currentFileFlow.value = state.mediaFile
            }
        }
        viewModelScope.launch {
            fileOperations.operationResult.collect { result ->
                when (result) {
                    is com.sza.fastmediasorter.wear.ui.player.common.PlayerOperationResult.Advance -> {
                        playFile(result.nextFile)
                    }
                    is com.sza.fastmediasorter.wear.ui.player.common.PlayerOperationResult.SetEmpty -> {
                        _uiState.update { it.copy(closeScreen = true) }
                    }
                    com.sza.fastmediasorter.wear.ui.player.common.PlayerOperationResult.Stay, null -> {}
                }
            }
        }

        // Auto-load if fileId is valid (from SavedStateHandle)
        if (fileId != -1L) {
            // S1683: navigation carries the id alone, so the shared set has to be pointed at it here
            // before any paging call can answer - same as the image viewer does.
            playbackSetManager.moveTo(fileId)
            syncSetPosition()
            attachToBackgroundSessionOrLoad()
        }

        // S1701: the stored flag is the single source of truth - it feeds both the control that
        // renders it and the set that resolves the successor, so the two can never disagree about
        // which order is active.
        viewModelScope.launch {
            preferencesRepository.isShuffleEnabled.collect { enabled ->
                playbackSetManager.shuffleEnabled = enabled
                _uiState.update { it.copy(isShuffleEnabled = enabled) }
            }
        }

        viewModelScope.launch {
            preferencesRepository.backgroundPlaybackEnabled.collect { backgroundPlaybackEnabled = it }
        }

        // Subscribe to remote playback commands from phone
        viewModelScope.launch {
            WatchPlaybackCommandEvents.commandFlow.collect { command ->
                val endsTheSound = command == WearPlaybackCommand.PLAY_PAUSE || command == WearPlaybackCommand.STOP
                if (endsTheSound && playbackHandedOff && backgroundSessionState.session.value != null) {
                    // The sound is the service's now; this screen's own player is silent and has nothing to pause.
                    context.stopService(WearPlaybackService.stopIntent(context))
                    return@collect
                }
                when (command) {
                    WearPlaybackCommand.PLAY_PAUSE -> togglePlayPause()
                    WearPlaybackCommand.NEXT -> {
                        skipToNext()
                    }
                    WearPlaybackCommand.PREVIOUS -> {
                        skipToPrevious()
                    }
                    WearPlaybackCommand.STOP -> {
                        exoPlayer.stop()
                        streamPlaybackSession.stop()
                    }
                }
            }
        }
    }

    fun onHostStarted() {
        isHostVisible = true
        val offered = if (playbackHandedOff) playerHandoff.withdraw() else null
        if (offered != null) {
            // Back before the service started: release the unclaimed copy hold and keep playing without re-preparing.
            playbackHandedOff = false
            networkTrack.cancelHandOver()
            takePlayer(offered)
            replayRunningPlayer(exoPlayer, playerListener, _uiState)
            val copy = networkTrack.currentCopy
            val selection = networkSelection
            if (copy != null && selection != null) {
                loadJob?.cancel()
                loadJob = viewModelScope.launch { prefetchOnceCopied(copy, selection) }
            }
        } else if (backgroundSessionState.session.value != null) {
            attachToBackgroundSessionOrLoad()
        } else if (playbackHandedOff) {
            // The background session ended while the screen was away: the track stays open here, paused.
            playbackHandedOff = false
            exoPlayer.prepare()
        }
    }

    /**
     * S2166 (strategic goal 5): the screen takes the running session back instead of preparing a
     * second player on the same track, which is what the owner would hear as the music restarting.
     *
     * The service is stopped either way. A session on another file is still somebody's sound coming
     * out of the watch, and opening a track while a different one plays in the background is the one
     * case where two players really would be audible at once.
     */
    private fun attachToBackgroundSessionOrLoad() {
        val background = backgroundSessionState.session.value
        if (background == null) {
            // A player an earlier screen left for a service that has not started yet would sound beside this one.
            playerHandoff.withdraw()?.let { stale ->
                stale.player.release()
                networkAudioCopies.cancelHandOver()
            }
            loadMediaFile()
            return
        }
        // FMSAND-4490: before reclaim/stop, which lets the service's hold go and would take an unfinished copy with it.
        val copy = networkTrack.adopt(background.mediaUri)
        val handed = playerHandoff.reclaim()
        if (handed == null) {
            context.startService(WearPlaybackService.stopIntent(context))
        }
        backgroundSessionState.clear()
        playbackHandedOff = false
        loadJob?.cancel()
        handed?.let(::takePlayer)
        resumeHandedBackSession(background, copy, isStillRunning = handed != null)
    }

    /** FMSAND-6161: makes [next] the player of this screen. The one it replaces is the caller's to release. */
    private fun switchPlayer(next: ExoPlayer) {
        progressTicker.stop()
        exoPlayer.removeListener(playerListener)
        exoPlayer = next
        progressTicker = createAudioProgressTicker(viewModelScope, next, onProgressPosition)
        next.addListener(playerListener)
        _uiState.update { it.copy(isPlaying = next.isPlaying, isPlaybackRequested = next.playWhenReady) }
        updateStallWatch()
    }

    /** The running player comes to this screen; the silent one that stood in for it is released. */
    private fun takePlayer(handed: WearHandedPlayer) {
        val silent = exoPlayer
        switchPlayer(handed.player)
        silent.release()
        elapsedCarry = handed.elapsedCarry
    }

    /**
     * The metadata still comes from the repository, because the session carries what was playing and
     * not what the screen has to draw around it - title, cover and favourite mark are the screen's.
     *
     * @param isStillRunning the service's player came along and goes on playing; without it the item is prepared again.
     */
    private fun resumeHandedBackSession(
        background: WearBackgroundSession,
        copy: NetworkAudioCopy?,
        isStillRunning: Boolean
    ) {
        viewModelScope.launch {
            val targetFileId = if (background.fileId != WearPlaybackService.NO_FILE_ID) {
                background.fileId
            } else {
                fileId
            }
            val carried = background.elapsedCarry
            val shownPositionMs = if (isStillRunning) {
                val positionMs = exoPlayer.currentPosition.coerceAtLeast(0L)
                elapsedCarry?.elapsedAt(positionMs) ?: positionMs
            } else {
                elapsedCarry = carried?.let { WearElapsedCarry(it.elapsedAt(background.positionMs)) }
                elapsedCarry?.carriedMs ?: background.positionMs
            }
            restoreHandedBackMetadata(background.copy(positionMs = shownPositionMs), targetFileId)
            // S4902: the service may have walked to another endpoint; the screen follows it, not its own stale one.
            background.broadcastRoute?.let {
                networkSelection = networkSelection?.copy(streamUri = background.mediaUri, broadcastRoute = it)
            }
            playbackSetManager.moveTo(targetFileId)
            syncSetPosition()
            checkFavoriteState()
            background.streamMediaKind?.let(streamPlaybackSession::prepare)
            val selection = networkSelection
            val handled = finishResumedSession(
                background = background,
                copy = copy,
                selection = selection,
                carried = carried,
                isStillRunning = isStillRunning,
                exoPlayer = exoPlayer,
                playerListener = playerListener,
                uiState = _uiState,
                progressTicker = progressTicker,
                streamPlaybackSession = streamPlaybackSession,
                onPublish = ::publishPlaybackState
            )
            when (handled) {
                ResumeAction.OpenNetwork -> if (selection != null) {
                    loadJob?.cancel()
                    loadJob = viewModelScope.launch { loadNetworkAudio(selection) }
                }
                ResumeAction.Prefetch -> if (copy != null && selection != null) {
                    loadJob?.cancel()
                    loadJob = viewModelScope.launch { prefetchOnceCopied(copy, selection) }
                }
                ResumeAction.Done -> Unit
            }
        }
    }

    private suspend fun restoreHandedBackMetadata(background: WearBackgroundSession, targetFileId: Long) {
        val selected = selectedMediaManager.getSelectedFileById(targetFileId)
        val file = if (selected == null) {
            mediaRepository.getMediaFileById(targetFileId, MediaType.MUSIC)
                ?: playbackSetManager.currentSet.value?.current
        } else {
            null
        }
        networkSelection = applyHandedBackMetadata(
            background = background,
            selected = selected,
            file = file,
            currentSelection = networkSelection,
            uiState = _uiState,
            onFetchArt = ::fetchRemoteAlbumArt
        )
    }

    /**
     * S1683: move to the neighbouring file of the same browsed set without returning to the list.
     * A set that cannot answer leaves the current file playing rather than stopping on nothing.
     */
    fun skipToNext() {
        val next = playbackSetManager.next() ?: return
        playFile(next)
    }

    fun skipToPrevious() {
        val previous = playbackSetManager.previous() ?: return
        playFile(previous)
    }

    /**
     * S1683: plays a file the set moved to through the same two branches first open uses - a network
     * file re-enters the download path carrying the source id its selection held, a local one goes
     * straight to its MediaStore uri. Reusing the branches is what keeps paging and first open from
     * drifting apart.
     */
    private fun playFile(file: WearMediaFile) {
        streamPlaybackSession.clear()
        exoPlayer.stop()
        exoPlayer.clearMediaItems()
        elapsedCarry = null
        _uiState.update {
            it.withMediaFile(file).copy(currentPositionMs = 0, durationMs = 0, error = null, streamFailure = null)
        }
        fetchRemoteAlbumArt(file)
        val selection = networkSelection
        if (selection != null) {
            // S2039: the paged-to file becomes the remembered selection, not just the argument of one
            // call. The mark is resolved from that selection, so leaving it on the previous file showed
            // the previous station's star over the current one.
            val paged = pagedSelection(selection, file)
            networkSelection = paged
            checkFavoriteState()
            loadJob?.cancel()
            loadJob = viewModelScope.launch { loadNetworkAudio(paged) }
        } else {
            loadJob?.cancel()
            checkFavoriteState()
            playLocalFile(file)
        }
        syncSetPosition()
    }

    /**
     * S1689: the cover in the file wins; the network is asked only when there is none and the user
     * asked for it. The setting has existed - and been offered on two screens - since before
     * anything read it, so this is the call that makes the switch mean something.
     */
    private fun fetchRemoteAlbumArt(file: WearMediaFile) {
        viewModelScope.launch {
            val url = resolveAlbumArt(file)
            if (url != null) {
                _uiState.update { state ->
                    // The track may have paged on while the lookup was in flight; a late answer
                    // must not paint the previous track's cover over the current one. Until it
                    // arrives the waves-and-particles background stands in, which is the correct
                    // no-cover state.
                    if (state.mediaFile?.id == file.id) state.copy(albumArtUrl = url) else state
                }
            }
        }
    }

    /** S1683: keeps the position marker in step with the set on first open and on every page. */
    private fun syncSetPosition() = syncSetPosition(playbackSetManager, _uiState)

    private fun playLocalFile(file: WearMediaFile) = playLocalAudioFile(file, exoPlayer, _uiState)

    private fun loadMediaFile() {
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            networkSelection = loadAudioMediaFile(
                fileId = fileId,
                selectedMediaManager = selectedMediaManager,
                mediaRepository = mediaRepository,
                exoPlayer = exoPlayer,
                uiState = _uiState,
                onCheckFavorite = ::checkFavoriteState,
                onFetchArt = ::fetchRemoteAlbumArt,
                onLoadNetwork = ::loadNetworkAudio
            ) ?: networkSelection
        }
    }

    /**
     * Play a network audio file from its cached copy - ExoPlayer cannot read a remote InputStream
     * directly. S1687: which protocol that download speaks is the use case's decision, not this
     * screen's; this view model used to call SMB unconditionally and broke every other source.
     *
     * FMSAND-4490: the player starts on the first bytes and reads the copy while it grows. Over the Bluetooth proxy
     * the whole copy of an ordinary track is a minute, and the wearer used to hear nothing until it ended.
     */
    private suspend fun loadNetworkAudio(selected: SelectedMedia) {
        when {
            refuseUnsupportedWavAudio(selected.file, exoPlayer, _uiState) -> Unit
            selected.isDirectStream -> startDirectStreamAudio(
                selected = selected,
                streamPlaybackSession = streamPlaybackSession,
                exoPlayer = exoPlayer,
                uiState = _uiState,
            )
            else -> startCachedNetworkAudio(
                selected = selected,
                networkTrack = networkTrack,
                exoPlayer = exoPlayer,
                uiState = _uiState,
                onCopied = { copy -> prefetchOnceCopied(copy, selected) },
            )
        }
    }

    /**
     * S4471: starts the download of the track that follows [current], so the gap at its end holds no transfer.
     *
     * FMSAND-4490: only once [copy] is whole. Two copies would share the Bluetooth proxy, and the one that plays needs
     * most of it. After a hand-over the set moves in the service, so there is nothing here to fetch ahead for.
     */
    private suspend fun prefetchOnceCopied(copy: NetworkAudioCopy, current: SelectedMedia) {
        if (copy.content.awaitEnd() && !playbackHandedOff) {
            nextPrefetchSelection(current)?.let(networkTrack::prefetch)
        }
    }

    /**
     * S4471: the selection to fetch ahead, built exactly as [playFile] builds its paged selection so the
     * two keys meet. Loop repeats the file on screen and a set of one has no successor. A file in use is
     * never evicted, so the cap holds only while the pair fits it: a next file that does not fit beside the
     * playing one - or one of unknown size - is left to the normal download.
     */
    private fun nextPrefetchSelection(current: SelectedMedia): SelectedMedia? =
        nextNetworkAudioPrefetchSelection(
            current = current,
            playbackSetManager = playbackSetManager,
            isLooping = _uiState.value.playbackMode == WearPlaybackMode.LOOP
        )

    fun togglePlayPause() {
        // S4471: until the track can sound there is nothing to play or pause, and the ring on the button says so.
        if (_uiState.value.isFetchingFile) {
            return
        }
        streamPlaybackSession.togglePlayPause(exoPlayer)
    }

    /**
     * S4473: the Retry of the failure screen. An errored player sits idle and `play()` does not prepare it
     * again, so the load path that opened the track is entered afresh - the network one with the selection
     * paging kept current, a local file by its uri, and the first-open path when neither is remembered.
     */
    fun retryPlayback() {
        val failure = _uiState.value.streamFailure ?: return
        _uiState.update { it.withRetryStarted() }
        exoPlayer.stop()
        exoPlayer.clearMediaItems()
        loadJob?.cancel()
        val selection = networkSelection
        val file = _uiState.value.mediaFile
        val route = selection?.broadcastRoute
        when {
            // S4610: a retry is a reconnect, which starts at the top of the endpoint list (DEVICE-EXCHANGE 7.7).
            route != null -> broadcastWalk.walk(route, fromTop = true, failure = failure)
            selection != null -> loadJob = viewModelScope.launch { loadNetworkAudio(selection) }
            file != null -> playLocalFile(file)
            else -> loadMediaFile()
        }
    }

    /** S3217: a file has no live edge, so only a direct stream is re-prepared. */
    fun jumpToLive() {
        if (!_uiState.value.isStream) return
        streamPlaybackSession.jumpToLive(exoPlayer)
    }

    /**
     * S1701: writes the new order to settings and lets the collector above publish it back, so the
     * screen never holds a copy that a failed write could leave stale.
     */
    fun toggleShuffle() {
        togglePlaybackMode()
    }

    /**
     * S1683: blanks the screen without touching playback, and any touch on the black screen calls this
     * again. The flag lives here rather than in the composition so it survives a recomposition, and it
     * dies with this view model when the player is left - a screen reopened is never already dark.
     */
    fun toggleDimmed() {
        // The twice-a-second position update deliberately keeps running while the screen is dark.
        // Stopping it was tried and measured on the watch: 679 ticks per ten seconds against 672 with
        // it running, so the recomposition it drives is not what the dark screen costs, and the extra
        // stop/restart/refresh path bought nothing. What the screen does cost is tracked in S1709.
        _uiState.update { it.copy(isDimmed = !it.isDimmed) }
    }

    /**
     * S0902 made this pause unconditional because playback belonged to the screen, and without it a
     * backgrounded or screen-off host kept playing with `onCleared` as the only teardown edge. S2166
     * makes it conditional rather than removing it: the sound may now outlive the screen, but only
     * when a foreground service takes ownership of it, which is the part S0902 had no way to do.
     * With the setting off, or on a player that is not playing, S0902's behaviour stands exactly.
     */
    fun onHostStopped() {
        isHostVisible = false
        val action = WearBackgroundPlaybackPolicy.onHostStopped(
            backgroundPlaybackEnabled = backgroundPlaybackEnabled,
            isAudioContent = true,
            isPlaying = exoPlayer.isPlaying
        )
        when (action) {
            HostStopAction.Pause -> {
                // FMSAND-4490: the display goes dark long before a track with its index at the end can sound, and a
                // pause here would leave it silent for good. Before its first sound a fetched track keeps its start.
                if (!_uiState.value.isFetchingFile) {
                    exoPlayer.pause()
                }
                streamPlaybackSession.stop()
            }
            HostStopAction.HandOff -> handOffToPlaybackService()
        }
    }

    /**
     * Strategic §7 names two owners of one playing player as the defect to design against, so the
     * screen's player goes quiet as the service's starts - the handover is an exchange, not a second
     * player on the same track. The item is taken from the player rather than from the ui state
     * because it is already resolved there: a cached copy for a downloaded network file, the stream
     * uri for a direct one, and the MediaStore uri for a local file.
     */
    private fun handOffToPlaybackService() {
        val item = exoPlayer.currentMediaItem
        val uri = item?.localConfiguration?.uri?.toString()
        if (item == null || uri == null) return
        val positionMs = exoPlayer.currentPosition.coerceAtLeast(0L)
        val isLive = networkSelection?.isDirectStream == true &&
            (exoPlayer.isCurrentMediaItemLive || exoPlayer.duration == C.TIME_UNSET)
        val liveCarry = if (isLive) (elapsedCarry ?: WearElapsedCarry()) else null
        val intent = buildHandoffIntent(
            context = context,
            playingFileId = _uiState.value.mediaFile?.id ?: fileId,
            uri = uri,
            positionMs = positionMs,
            networkSelection = networkSelection,
            liveCarry = liveCarry
        )
        backgroundSessionState.handOffBroadcast(uri, networkSelection?.broadcastRoute, playedBroadcastId)
        playerHandoff.offer(WearHandedPlayer(exoPlayer, positionMs, liveCarry))
        try {
            ContextCompat.startForegroundService(context, intent)
        } catch (e: IllegalStateException) {
            Timber.w(e, "Background playback refused at host stop; pausing instead")
            playerHandoff.withdraw()
            exoPlayer.pause()
            streamPlaybackSession.stop()
            return
        }
        playbackHandedOff = true
        networkTrack.handOver()
        switchPlayer(playerProvider.get())
        elapsedCarry = setStandInPlayerItem(exoPlayer, item, positionMs, isLive, liveCarry)
        // stop(), not clear(): keep the kind so a resume on this screen retains its channel type.
        streamPlaybackSession.stop()
    }

    /** The progress bar added in S1701 phase 02 is how this screen seeks; the bezel carries volume. */
    fun onVolumeStep(up: Boolean) = volumeController.onStep(up)

    /**
     * S2802: the screen shows the volume from the moment it opens, so the level has to be read
     * before the first bezel step rather than as its by-product.
     */
    fun onVolumeRefresh() = volumeController.refresh()

    fun seekTo(positionMs: Long) {
        exoPlayer.seekTo(positionMs)
        _uiState.update { it.copy(currentPositionMs = positionMs) }
    }

    fun seekForward() = seekTo(forwardSeekTarget(exoPlayer))

    fun seekBackward() = seekTo(backwardSeekTarget(exoPlayer))

    private fun publishPlaybackState() {
        val state = _uiState.value
        val activeSelection = networkSelection ?: selectedMediaManager.getSelectedFileById(fileId)
        val openedSelection = selectedMediaManager.getSelectedFileById(fileId)
        publishAudioPlaybackState(
            scope = viewModelScope,
            state = state,
            openedSelection = openedSelection,
            activeSelection = activeSelection,
            publishPlaybackStateUseCase = publishPlaybackStateUseCase,
            nowPlayingRepository = nowPlayingRepository
        )
    }

    fun togglePlaybackMode() {
        val nextMode = _uiState.value.playbackMode.next()
        val isShuffle = nextMode == WearPlaybackMode.SHUFFLE
        _uiState.update { it.copy(playbackMode = nextMode, isShuffleEnabled = isShuffle) }
        viewModelScope.launch { preferencesRepository.setShuffleEnabled(isShuffle) }
    }

    /**
     * S2531: hands what this screen is playing to the phone, which owns the Cast session, or ends the
     * one already running - one entry, and the phone's reported state decides which of the two it is.
     */
    fun toggleCast() {
        if (castManager.castState.value.isCasting) {
            castManager.stopCasting()
            return
        }
        val file = _uiState.value.mediaFile ?: return
        castManager.castCurrentFile(file, networkSelection, WearCastMediaType.AUDIO)
    }

    fun toggleFavorite() {
        val identity = currentFavoriteIdentity() ?: return
        val file = _uiState.value.mediaFile
        val isStream = _uiState.value.isStream
        viewModelScope.launch {
            _isFavorite.value = toggleAudioFavorite(
                identity = identity,
                file = file,
                isStream = isStream,
                currentlyFavorite = _isFavorite.value,
                toggleFavoriteUseCase = toggleFavoriteUseCase
            )
        }
    }

    /** S2497: toggles stream pin state separately from favorite. */
    fun togglePin() {
        val identity = currentFavoriteIdentity() ?: return
        if (_uiState.value.isStream) {
            viewModelScope.launch {
                val nextState = toggleStreamPinUseCase.toggle(identity.filePath, _isPinned.value)
                _isPinned.value = nextState
            }
        }
    }

    /** Re-reads the marks for whatever is open now, so paging to another track cannot show a stale mark. */
    private fun checkFavoriteState() {
        val identity = currentFavoriteIdentity()
        if (identity == null) {
            _isFavorite.value = false
            _isPinned.value = false
            return
        }
        viewModelScope.launch {
            val marked = toggleFavoriteUseCase.isFavorite(identity.sourceId, identity.filePath)
            val pinned = _uiState.value.isStream && toggleStreamPinUseCase.isPinned(identity.filePath)
            // Reads race across page turns; only the answer for the file still on screen is kept.
            if (currentFavoriteIdentity() != identity) return@launch
            _isFavorite.value = marked
            _isPinned.value = pinned
        }
    }

    /**
     * The remembered selection wins here: it tracks paging, while the manager still answers with
     * whatever file this screen was opened on. The identity rule itself is shared with the video player.
     */
    private fun currentFavoriteIdentity() = resolveFavoriteIdentity(
        selected = networkSelection ?: selectedMediaManager.getSelectedFileById(fileId),
        fallbackUri = _uiState.value.mediaFile?.uri?.toString()
    )

    /** S2849: asked after anything that could have started or ended a stall. */
    private fun updateStallWatch() = updateAudioStallWatch(exoPlayer, stallWatchdog)

    /**
     * S2849: pausing is what ends the retry loop, and it is also what releases the display - the
     * screen-off hold follows `playWhenReady`, so the same call that stops the refetching lets the
     * watch sleep. The mode is left as well, because a black sheet over a stopped stream hides the
     * one thing the wearer now needs to see.
     */
    private fun onPlaybackStalled() = stopStalledAudio(
        context = context,
        exoPlayer = exoPlayer,
        streamPlaybackSession = streamPlaybackSession,
        networkTrack = networkTrack,
        uiState = _uiState
    )

    override fun onCleared() {
        super.onCleared()
        stallWatchdog.cancel()
        Timber.d("AudioPlayerViewModel cleared")
        progressTicker.stop()
        volumeController.cancel()
        streamPlaybackSession.clear()
        exoPlayer.removeListener(playerListener)
        // viewModelScope is already cancelled by the time onCleared runs, so a launch there never starts.
        if (!playbackHandedOff) {
            applicationScope.launch { nowPlayingRepository.clearPlayingFlag() }
        }
        // S0725: this VM owns its ExoPlayer (no longer a process singleton) - release native resources
        // (HandlerThread, AudioTrack/audio-focus, codecs) instead of just stop()+clearMediaItems().
        exoPlayer.release()
        networkTrack.close()
    }
}

/**
 * S1683: the cover travels with the file, so both fields are written in one place. `albumArtUrl`
 * was declared from the start and never assigned anywhere, which is what happens when the file
 * and its cover are published from separate call sites.
 */
private fun createAudioProgressTicker(
    scope: CoroutineScope,
    player: ExoPlayer,
    onPosition: (Long) -> Unit
): PlaybackProgressTicker = PlaybackProgressTicker(scope, player, onPosition)

private fun applyIcyHeaders(
    uiState: MutableStateFlow<AudioPlayerUiState>,
    headers: IcyHeaders
) {
    uiState.update { state ->
        val current = state.station ?: WearStationInfo()
        state.copy(
            station = current.copy(
                name = headers.name ?: current.name,
                genre = headers.genre ?: current.genre,
                bitrateKbps = headers.bitrate.takeIf { it > 0 }?.div(BITS_PER_KILOBIT)
                    ?: current.bitrateKbps
            )
        )
    }
}

/** Tells the screen once what its listener missed while the player was running elsewhere. */
private fun replayRunningPlayer(
    player: ExoPlayer,
    listener: Player.Listener,
    uiState: MutableStateFlow<AudioPlayerUiState>
) {
    listener.onMediaMetadataChanged(player.mediaMetadata)
    player.currentTracks.icyHeaders()?.let { applyIcyHeaders(uiState, it) }
    listener.onPlaybackStateChanged(player.playbackState)
    listener.onIsPlayingChanged(player.isPlaying)
}

/**
 * S3099: what the decoder ended up with, as the fallback under the ICY headers - a station that
 * sends no headers at all still has a codec and, usually, a bitrate. The header value wins where
 * both exist, because it is what the station says it broadcasts.
 */
private fun refreshStationFormat(player: ExoPlayer, uiState: MutableStateFlow<AudioPlayerUiState>) {
    val format = player.audioFormat
    if (!uiState.value.isStream || format == null) return
    val codec = WearStationInfo.codecLabel(format.sampleMimeType)
    val bitrate = format.bitrate.takeIf { it > 0 }?.div(BITS_PER_KILOBIT)
    uiState.update { state ->
        val current = state.station ?: WearStationInfo()
        state.copy(
            station = current.copy(
                bitrateKbps = current.bitrateKbps ?: bitrate,
                codec = codec ?: current.codec
            )
        )
    }
}

private fun syncSetPosition(
    playbackSetManager: PlaybackSetManager,
    uiState: MutableStateFlow<AudioPlayerUiState>
) {
    val set = playbackSetManager.currentSet.value ?: return
    uiState.update { it.copy(setIndex = set.index, setSize = set.files.size) }
}

private fun playLocalAudioFile(
    file: WearMediaFile,
    exoPlayer: ExoPlayer,
    uiState: MutableStateFlow<AudioPlayerUiState>
) {
    if (refuseUnsupportedWavAudio(file, exoPlayer, uiState)) return
    exoPlayer.setMediaItem(file.uri.toPlayerItem(file.toPlayerMetadata()))
    exoPlayer.prepare()
    exoPlayer.playWhenReady = true
}

private fun updateAudioStallWatch(player: ExoPlayer, watchdog: WearPlaybackStallWatchdog) {
    val playbackState = player.playbackState
    watchdog.onActivityChanged(
        WearPlaybackStallPolicy.activityOf(
            playWhenReady = player.playWhenReady,
            isPlaying = player.isPlaying,
            isEndedOrIdle = playbackState == Player.STATE_ENDED || playbackState == Player.STATE_IDLE
        )
    )
}

private fun applyHandedBackMetadata(
    background: WearBackgroundSession,
    selected: SelectedMedia?,
    file: WearMediaFile?,
    currentSelection: SelectedMedia?,
    uiState: MutableStateFlow<AudioPlayerUiState>,
    onFetchArt: (WearMediaFile) -> Unit
): SelectedMedia? = when {
    selected != null -> {
        uiState.update {
            it.withMediaFile(selected.file).copy(
                isStream = selected.sourceId == SOURCE_ID_STREAM,
                currentPositionMs = background.positionMs,
                isPlaying = background.isPlaying
            )
        }
        onFetchArt(selected.file)
        if (selected.isNetworkSource) selected else currentSelection
    }
    file != null -> {
        uiState.update {
            it.withMediaFile(file).copy(
                isStream = background.streamMediaKind != null || it.isStream,
                currentPositionMs = background.positionMs,
                isPlaying = background.isPlaying
            )
        }
        onFetchArt(file)
        // S3395: a stream reached by paging is in neither store, so follow the set's answer.
        restoreHandedBackSelection(currentSelection, background, file)
    }
    else -> {
        uiState.update {
            it.copy(
                currentPositionMs = background.positionMs,
                isPlaying = background.isPlaying
            )
        }
        currentSelection
    }
}

private enum class ResumeAction { OpenNetwork, Prefetch, Done }

@Suppress("LongParameterList")
private fun finishResumedSession(
    background: WearBackgroundSession,
    copy: NetworkAudioCopy?,
    selection: SelectedMedia?,
    carried: WearElapsedCarry?,
    isStillRunning: Boolean,
    exoPlayer: ExoPlayer,
    playerListener: Player.Listener,
    uiState: MutableStateFlow<AudioPlayerUiState>,
    progressTicker: PlaybackProgressTicker,
    streamPlaybackSession: StreamPlaybackSessionManager,
    onPublish: () -> Unit
): ResumeAction = when {
    copy == null && selection != null && !selection.isDirectStream -> ResumeAction.OpenNetwork
    isStillRunning -> {
        replayRunningPlayer(exoPlayer, playerListener, uiState)
        if (copy != null && selection != null) ResumeAction.Prefetch else ResumeAction.Done
    }
    else -> {
        val metadata = uiState.value.mediaFile?.toPlayerMetadata()
        exoPlayer.setMediaItem(Uri.parse(background.mediaUri).toPlayerItem(metadata, copy))
        exoPlayer.prepare()
        if (carried == null) exoPlayer.seekTo(background.positionMs)
        exoPlayer.playWhenReady = background.isPlaying
        if (background.isPlaying) {
            progressTicker.start()
            streamPlaybackSession.withWideChannel()
        }
        onPublish()
        if (copy != null && selection != null) ResumeAction.Prefetch else ResumeAction.Done
    }
}

private fun buildHandoffIntent(
    context: Context,
    playingFileId: Long,
    uri: String,
    positionMs: Long,
    networkSelection: SelectedMedia?,
    liveCarry: WearElapsedCarry?
): android.content.Intent {
    val streamMediaKind = ClassifyWearStreamMediaKindUseCase.AUDIO
        .takeIf { networkSelection?.isDirectStream == true }
    val networkSourceId = networkSelection?.takeIf { it.isNetworkSource && !it.isDirectStream }?.sourceId
    val intent = WearPlaybackService.startIntent(
        context = context,
        fileId = playingFileId,
        mediaUri = uri,
        positionMs = if (liveCarry != null) 0L else positionMs,
        streamMediaKind = streamMediaKind,
        networkSourceId = networkSourceId
    )
    intent.putExtra(WearPlaybackService.EXTRA_PLAYER_OFFERED, true)
    networkSelection?.streamChannelUrl?.let {
        intent.putExtra(WearPlaybackService.EXTRA_STREAM_CHANNEL_URL, it)
    }
    if (liveCarry != null) {
        intent.putExtra(WearPlaybackService.EXTRA_ELAPSED_CARRY_MS, liveCarry.elapsedAt(positionMs))
    }
    return intent
}

private fun setStandInPlayerItem(
    exoPlayer: ExoPlayer,
    item: androidx.media3.common.MediaItem,
    positionMs: Long,
    isLive: Boolean,
    liveCarry: WearElapsedCarry?
): WearElapsedCarry? {
    return if (isLive) {
        exoPlayer.setMediaItem(item)
        liveCarry?.let { WearElapsedCarry(it.elapsedAt(positionMs)) }
    } else {
        exoPlayer.setMediaItem(item, positionMs)
        null
    }
}

@Suppress("LongParameterList")
private suspend fun loadAudioMediaFile(
    fileId: Long,
    selectedMediaManager: SelectedMediaManager,
    mediaRepository: WearMediaRepository,
    exoPlayer: ExoPlayer,
    uiState: MutableStateFlow<AudioPlayerUiState>,
    onCheckFavorite: () -> Unit,
    onFetchArt: (WearMediaFile) -> Unit,
    onLoadNetwork: suspend (SelectedMedia) -> Unit
): SelectedMedia? {
    val selectedMedia = selectedMediaManager.getSelectedFileById(fileId)
    return if (selectedMedia != null) {
        uiState.update {
            it.withMediaFile(selectedMedia.file).copy(isStream = selectedMedia.sourceId == SOURCE_ID_STREAM)
        }
        onCheckFavorite()
        if (selectedMedia.isNetworkSource) {
            Timber.d("Loading network audio: ${selectedMedia.file.name}")
            onLoadNetwork(selectedMedia)
            selectedMedia
        } else {
            Timber.d("Loading local audio from SelectedMediaManager: id=${selectedMedia.file.id}")
            onFetchArt(selectedMedia.file)
            playLocalAudioFile(selectedMedia.file, exoPlayer, uiState)
            null
        }
    } else {
        val file = mediaRepository.getMediaFileById(fileId, MediaType.MUSIC)
        if (file != null) {
            uiState.update { it.withMediaFile(file) }
            onFetchArt(file)
            onCheckFavorite()
            playLocalAudioFile(file, exoPlayer, uiState)
        } else {
            uiState.update { it.copy(isLoading = false, error = "File not found") }
        }
        null
    }
}

private suspend fun toggleAudioFavorite(
    identity: com.sza.fastmediasorter.wear.ui.player.common.WearFavoriteIdentity,
    file: WearMediaFile?,
    isStream: Boolean,
    currentlyFavorite: Boolean,
    toggleFavoriteUseCase: ToggleFavoriteUseCase
): Boolean {
    val fallbackName = identity.filePath.substringAfterLast('/').ifBlank { identity.filePath }
    val record = WearFavoriteRecord(
        sourceId = identity.sourceId,
        filePath = identity.filePath,
        displayName = file?.displayName ?: fallbackName,
        mimeType = file?.mimeType,
        itemKind = if (isStream) FAVORITE_ITEM_KIND_STREAM else null
    )
    return toggleFavoriteUseCase.toggle(record, currentlyFavorite)
}

private fun stopStalledAudio(
    context: Context,
    exoPlayer: ExoPlayer,
    streamPlaybackSession: StreamPlaybackSessionManager,
    networkTrack: NetworkAudioTrackManager,
    uiState: MutableStateFlow<AudioPlayerUiState>
) {
    Timber.w("AudioPlayerViewModel: no sound for %d ms, stopping the stalled stream", WEAR_PLAYBACK_STALL_TIMEOUT_MS)
    exoPlayer.pause()
    streamPlaybackSession.stop()
    if (networkTrack.isOpen) {
        exoPlayer.stop()
        networkTrack.close()
    }
    uiState.update {
        it.copy(
            isDimmed = false,
            isLoading = false,
            isFetchingFile = false,
            isPlaying = false,
            error = context.getString(R.string.wear_stream_stalled)
        )
    }
}

private fun publishAudioPlaybackState(
    scope: CoroutineScope,
    state: AudioPlayerUiState,
    openedSelection: SelectedMedia?,
    activeSelection: SelectedMedia?,
    publishPlaybackStateUseCase: PublishPlaybackStateUseCase,
    nowPlayingRepository: WearNowPlayingRepository
) {
    val payload = wearPlaybackStatePayload(
        selected = openedSelection,
        isPlaying = state.isPlaying,
        fileName = state.mediaFile?.name ?: "",
        positionMs = state.currentPositionMs,
        durationMs = state.durationMs,
        mediaType = "AUDIO"
    )
    val title = state.trackTitle?.takeIf { it.isNotBlank() } ?: state.mediaFile?.name ?: ""
    val subtitle = state.artistName?.takeIf { it.isNotBlank() }
    val streamUrl = activeSelection?.streamChannelUrl
    val fileTarget = resolveNowPlayingFileTarget(state.mediaFile, activeSelection, NOW_PLAYING_AUDIO_MIME)
    scope.launch {
        publishPlaybackStateUseCase(payload)
        if (title.isNotBlank()) {
            nowPlayingRepository.setNowPlaying(title, subtitle, streamUrl, fileTarget)
            nowPlayingRepository.setPlaying(state.isPlaying)
        }
    }
}

private fun startDirectStreamAudio(
    selected: SelectedMedia,
    streamPlaybackSession: StreamPlaybackSessionManager,
    exoPlayer: ExoPlayer,
    uiState: MutableStateFlow<AudioPlayerUiState>,
) {
    val mediaKind = ClassifyWearStreamMediaKindUseCase.AUDIO
    if (!streamPlaybackSession.prepare(mediaKind)) {
        uiState.update { it.copy(isLoading = false) }
        return
    }
    uiState.update { it.copy(isLoading = true) }
    exoPlayer.setMediaItem(Uri.parse(selected.streamUri).toPlayerItem(selected.file.toPlayerMetadata()))
    exoPlayer.prepare()
    uiState.update { it.copy(isLoading = false) }
    exoPlayer.playWhenReady = true
}

private suspend fun startCachedNetworkAudio(
    selected: SelectedMedia,
    networkTrack: NetworkAudioTrackManager,
    exoPlayer: ExoPlayer,
    uiState: MutableStateFlow<AudioPlayerUiState>,
    onCopied: suspend (NetworkAudioCopy) -> Unit,
) {
    uiState.update { it.copy(isLoading = true, isFetchingFile = true) }
    val opened = networkTrack.open(selected)
    // A page turn cancels this load; a copy that started anyway must not reach the player.
    currentCoroutineContext().ensureActive()
    opened.fold(
        onSuccess = { copy ->
            exoPlayer.setMediaItem(Uri.parse(copy.mediaUri).toPlayerItem(selected.file.toPlayerMetadata(), copy))
            exoPlayer.prepare()
            exoPlayer.playWhenReady = true
            // The ring stays until the player reports that it is ready to sound.
            onCopied(copy)
        },
        onFailure = { e ->
            uiState.update {
                it.copy(isLoading = false, isFetchingFile = false, error = "Failed to load: ${e.message}")
            }
        }
    )
}

private fun refuseUnsupportedWavAudio(
    file: WearMediaFile,
    exoPlayer: ExoPlayer,
    uiState: MutableStateFlow<AudioPlayerUiState>
): Boolean {
    if (!MediaMimeTypes.isUnsupportedAudioFile(file.name, file.mimeType)) return false
    Timber.w("AudioPlayerViewModel: unsupported WAV audio refused - name=%s", file.name)
    exoPlayer.stop()
    exoPlayer.clearMediaItems()
    uiState.update { it.copy(isLoading = false, isFetchingFile = false, error = "Unsupported audio format") }
    return true
}

private fun AudioPlayerUiState.withMediaFile(file: WearMediaFile): AudioPlayerUiState =
    copy(
        mediaFile = file,
        albumArtUrl = file.albumArt?.toString(),
        trackTitle = file.title?.takeIf { it.isNotBlank() },
        artistName = file.artist?.takeIf { it.isNotBlank() },
        // S3099: the station line describes the stream that is open, so it cannot survive a move
        // to another one - a stale name is worse than an empty row.
        station = null
    )

private fun pagedSelection(selection: SelectedMedia, file: WearMediaFile): SelectedMedia =
    selection.copy(
        file = file,
        streamUri = file.uri.toString(),
        streamChannelUrl = selection.streamChannelUrl?.let { normalizeWearStreamUrl(file.uri.toString()) }
    )

private fun restoreHandedBackSelection(
    current: SelectedMedia?,
    background: WearBackgroundSession,
    file: WearMediaFile
): SelectedMedia? =
    current?.copy(
        file = file,
        streamUri = file.uri.toString(),
        streamChannelUrl = background.streamChannelUrl
            ?: current.streamChannelUrl?.let { normalizeWearStreamUrl(file.uri.toString()) }
    ) ?: background.networkSourceId?.let { sourceId ->
        SelectedMedia(
            file = file,
            isNetworkSource = true,
            streamUri = file.uri.toString(),
            sourceId = sourceId
        )
    } ?: background.streamChannelUrl?.let { channelUrl ->
        SelectedMedia(
            file = file,
            isNetworkSource = true,
            streamUri = background.mediaUri,
            sourceId = SOURCE_ID_STREAM,
            isDirectStream = true,
            broadcastRoute = background.broadcastRoute,
            streamChannelUrl = channelUrl
        )
    }
