package com.sza.fastmediasorter.ui.player

import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Metadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.StuckPlayerException
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.extractor.metadata.icy.IcyInfo
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.logging.LoggingHelper
import com.sza.fastmediasorter.core.playback.RadioStreamBufferConfig
import com.sza.fastmediasorter.core.playback.StreamFailureSignal
import com.sza.fastmediasorter.core.playback.StreamPlaybackFailureReader
import com.sza.fastmediasorter.core.playback.WearCompanionPackages
import com.sza.fastmediasorter.core.playback.resilience.StreamEndedOutcome
import com.sza.fastmediasorter.core.playback.resilience.StreamEndedRule
import com.sza.fastmediasorter.core.playback.resilience.StreamFailureCode
import com.sza.fastmediasorter.core.playback.resilience.StreamFailureReason
import com.sza.fastmediasorter.core.playback.resilience.StreamServiceRetryDecision
import com.sza.fastmediasorter.core.playback.resilience.StreamServiceRetryPolicy
import com.sza.fastmediasorter.core.playback.resilience.toReason
import com.sza.fastmediasorter.core.util.errorUnlessCancellation
import com.sza.fastmediasorter.data.repository.StreamSourceRepository
import com.sza.fastmediasorter.domain.player.BackgroundPlaybackActivity
import com.sza.fastmediasorter.domain.player.BroadcastEndDecision
import com.sza.fastmediasorter.domain.player.BroadcastPlaybackPairs
import com.sza.fastmediasorter.domain.player.BroadcastPlaybackSessions
import com.sza.fastmediasorter.domain.player.BroadcastStopSignal
import com.sza.fastmediasorter.domain.repository.PlaybackPositionRepository
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.stats.StatsEvent
import com.sza.fastmediasorter.domain.stats.StatsSink
import com.sza.fastmediasorter.domain.stats.ViewKind
import com.sza.fastmediasorter.domain.usecase.streams.RecordStreamPlayOutcomeUseCase
import com.sza.fastmediasorter.ui.player.helpers.AudioPlaybackCommandDispatcher
import com.sza.fastmediasorter.ui.player.helpers.AudioPlaybackDeviceCallback
import com.sza.fastmediasorter.ui.player.helpers.AudioPlaybackDiagnosticsListener
import com.sza.fastmediasorter.ui.player.helpers.AudioPlaybackForwardingPlayer
import com.sza.fastmediasorter.ui.player.helpers.AudioPlaybackIcyMetadataUpdater
import com.sza.fastmediasorter.ui.player.helpers.AudioPlaybackListenClock
import com.sza.fastmediasorter.ui.player.helpers.AudioPlaybackPositionCoordinator
import com.sza.fastmediasorter.ui.player.helpers.AudioPlaybackSessionCallback
import com.sza.fastmediasorter.ui.player.helpers.AudioPlaybackSkipToastHelper
import com.sza.fastmediasorter.ui.player.helpers.AudioPlaybackWidgetSnapshotPublisher
import com.sza.fastmediasorter.ui.player.helpers.AudioServiceBroadcastEndManager
import com.sza.fastmediasorter.ui.player.helpers.AudioServiceBroadcastFailoverManager
import com.sza.fastmediasorter.ui.player.helpers.AudioServiceController
import com.sza.fastmediasorter.ui.player.helpers.AudioServiceStallWatchdog
import com.sza.fastmediasorter.ui.player.helpers.BroadcastStoppedNotifier
import com.sza.fastmediasorter.ui.player.helpers.NetworkAwareMediaSourceFactory
import com.sza.fastmediasorter.ui.player.helpers.ServiceRadioTrackInfoPublisher
import com.sza.fastmediasorter.ui.player.helpers.createAudioPlaceholderNotification
import com.sza.fastmediasorter.ui.player.helpers.createAudioResumePendingIntent
import com.sza.fastmediasorter.ui.player.helpers.createPlaybackRenderersFactory
import com.sza.fastmediasorter.widget.AudioNowPlayingSnapshotStore
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

/**
 * Audio-only background playback service using Media3 MediaSessionService.
 *
 * Scope: ONLY for audio files. Video playback is NOT affected -
 * video always goes through Activity ExoPlayer in VideoPlayerManager.
 *
 * This service creates its own ExoPlayer instance for audio playback.
 * When "Background playback" setting is OFF, audio plays through the existing
 * Activity ExoPlayer path (as before) and this service is not started.
 *
 * Lifecycle: starts on audio play (when background setting is ON),
 * survives Activity destruction, stops when playback ends or user stops.
 */
@AndroidEntryPoint
@UnstableApi
class AudioPlaybackService : MediaSessionService() {

    @Inject
    lateinit var playbackPositionRepository: PlaybackPositionRepository

    // S0473: usage-statistics sink. Fire-and-forget; no-ops when collection is disabled. Covers
    // background audio playback (this service is the audio path when background playback is ON).
    @Inject
    lateinit var statsSink: StatsSink

    // Lets the service stream SMB/SFTP/FTP/cloud URIs directly (no mandatory pre-cache to a local file),
    // so background-continue works for network audio the same way it does for local files.
    @Inject
    lateinit var networkMediaSourceFactory: NetworkAwareMediaSourceFactory

    @Inject
    lateinit var streamSourceRepository: StreamSourceRepository

    // S1536: the single writer of the StreamPlayed statistic, so the background path counts a radio
    // play exactly like the inline player does.
    @Inject
    lateinit var recordStreamPlayOutcome: RecordStreamPlayOutcomeUseCase

    // S2810: read by onConnect to refuse the Wear OS companion bridge. Collected into a volatile so the
    // deny check is a cheap read on the callback thread without a DataStore round-trip per controller.
    @Inject
    lateinit var settingsRepository: SettingsRepository

    // S4609: a broadcast the Streams screen left here resolves again from the top on a lost link or a new network.
    @Inject
    lateinit var broadcastFailover: AudioServiceBroadcastFailoverManager

    @Inject
    lateinit var broadcastStoppedNotifier: BroadcastStoppedNotifier

    // LIVE-BROADCAST items T and U for a broadcast left here: its stop after play gets one after-end reconnect.
    @Inject
    lateinit var broadcastEnd: AudioServiceBroadcastEndManager

    @Volatile
    private var suppressWearMediaTakeover: Boolean = false

    private var mediaSession: MediaSession? = null
    private var player: ExoPlayer? = null

    private val icyMetadataUpdater = AudioPlaybackIcyMetadataUpdater()
    private val autoStopHandler = Handler(Looper.getMainLooper())
    private val autoStopRunnable = Runnable {
        val p = player
        if (p == null || (!p.isPlaying && p.playbackState != Player.STATE_BUFFERING && p.playbackState != Player.STATE_READY)) {
            Timber.d("AudioPlaybackService: auto-stop - no new track loaded within timeout")
            stopSelf()
        }
    }

    // Position persistence for SFTP/SMB/FTP/Cloud audio
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val radioTrackInfo =
        ServiceRadioTrackInfoPublisher(serviceScope, { player }) { getString(R.string.streams_no_track_info) }
    private val positionCoordinator by lazy {
        AudioPlaybackPositionCoordinator(serviceScope, playbackPositionRepository)
    }
    private val skipToastHelper by lazy { AudioPlaybackSkipToastHelper(this, autoStopHandler) }

    // Number of tracks skipped in a row due to skippable source errors; reset once a track actually
    // reaches STATE_READY. Bounds the skip loop under REPEAT_MODE_ALL (see S0413 research/03).
    private var consecutiveSkipCount = 0

    // S1513: the whole reconnect decision - both life-stage windows, the attempt counter and the
    // S1291 bound on a stream that already played - now lives in pure code. This class keeps the
    // Handler that schedules it and the give-up effect, which here is dropping a foreground service.
    private val streamRetryPolicy = StreamServiceRetryPolicy()

    // S1536: the stream url whose play is already counted in this listening session, cleared on every
    // media-item transition. Deliberately not the policy's played flag: that one is seeded from
    // lastPlayedAt, so it is already true for any station played before, and answers a different
    // question - whether reconnecting is allowed, not whether this session was counted.
    private var streamPlayCountedUrl: String? = null

    // Stamped on every STATE_READY, never read at STATE_ENDED: a progressive source learns a duration
    // when its body ends, so at the end a live stream closed by its server looks like a finite file.
    private var liveWhilePlaying = false

    private val streamRetryRunnable = Runnable { retryCurrentStream() }

    private val stallWatchdog = AudioServiceStallWatchdog(
        handler = autoStopHandler,
        playerProvider = { player },
        onRecover = { reason, action ->
            val p = player ?: return@AudioServiceStallWatchdog
            AudioServiceStallWatchdog.applyRecovery(
                this,
                p,
                reason,
                action,
                consecutiveSkipCount,
                skipToastHelper.currentItemDisplayName(p),
                { consecutiveSkipCount++ },
                skipToastHelper::showSkipMessage,
            ) {
                val url = currentStreamUrl()
                forwardStreamFailure(StreamFailureReason.UNREACHABLE, url, StreamFailureCode.UNREACHABLE)
                endFailedPlayback(notify = broadcastFailover.isLeftToService(url))
            }
        },
    )

    private val audioDiagListener = AudioPlaybackDiagnosticsListener { player }
    private val audioDeviceCallback = AudioPlaybackDeviceCallback()
    private val listenClock by lazy { AudioPlaybackListenClock(Handler(Looper.getMainLooper()), statsSink) }

    companion object {
        private const val AUTO_STOP_DELAY_MS = 10_000L
        private const val STREAM_OUTCOME_OK = "OK"
        private const val STREAM_KIND_AUDIO = "AUDIO"
        const val ACTION_WIDGET_COMMAND = "com.sza.fastmediasorter.action.AUDIO_WIDGET_COMMAND"
        const val EXTRA_WIDGET_COMMAND = "extra_widget_command"
        const val WIDGET_COMMAND_PLAY_PAUSE = "play_pause"
        const val WIDGET_COMMAND_NEXT = "next"
        const val WIDGET_COMMAND_PREVIOUS = "previous"
        const val WIDGET_COMMAND_FAVORITE_REFRESH = "favorite_refresh"

        @Volatile
        var isRunning: Boolean = false

        // A bound controller keeps the service alive after Stop emptied the player, so [isRunning] alone
        // does not mean anything is playing or paused.
        @Volatile
        var hasQueuedMedia: Boolean = false
            private set

        /**
         * S2810 / S2941: the Wear OS companion packages that bridge the phone's active MediaSession
         * to the watch's system "now playing" surface. Refused in
         * [AudioSessionCallback.onConnect] when `suppressWearMediaTakeover` is on or when a listen
         * session is live ([RadioStreamBufferConfig.isLiveSession]), so the watch stops surfacing
         * this service's player. The package set - exact companion apps plus the Samsung per-model
         * plugin family - lives in [WearCompanionPackages], which is unit-tested in isolation.
         */
        const val WEAR_COMPANION_PACKAGE = WearCompanionPackages.GOOGLE_WEAR_COMPANION_PACKAGE
        const val SAMSUNG_WEAR_COMPANION_PACKAGE = WearCompanionPackages.SAMSUNG_WEAR_COMPANION_PACKAGE

        /** Direction for the next navigation event triggered via hardware media buttons.
         *  Set by ForwardingPlayer when the user presses NEXT or PREVIOUS.
         *  Read (and reset) by PlayerActivity.onAudioServicePlaybackEnded. */
        const val DIRECTION_NEXT = 1
        const val DIRECTION_PREV = -1

        @Volatile
        var pendingDirection: Int = DIRECTION_NEXT

        /** Resource/playlist context of the currently playing audio.
         *  Set by PlayerMediaLoaderManager before starting playback so the notification
         *  contentIntent (sessionActivity) can navigate back to the exact player screen.
         *  -1L means unknown (e.g. legacy single-file mode without resource context). */
        @Volatile
        var currentResourceId: Long = -1L

        @Volatile
        var currentInitialIndex: Int = 0

        /** Original network path (sftp:// / smb:// / ftp://) of the currently playing file.
         *  Set by PlayerMediaLoaderManager before starting playback so position can be
         *  saved/restored using a stable, cache-path-independent key (ADR-2, S0172).
         *  Empty string = local file (position handled by VideoPlayerManager). */
        @Volatile
        var currentOriginalPath: String = ""

        /** Path of the queue item being played; follows media keys and auto-advance, unlike the initial index. */
        @Volatile
        var currentItemSourcePath: String? = null

        /** File a reopened player must land on; a single-item network source carries only [currentOriginalPath]. */
        val resumeFilePath: String?
            get() = currentItemSourcePath ?: currentOriginalPath.takeIf(String::isNotEmpty)

        /** Clears in-memory session context so relaunch checks never target a stopped session. */
        fun clearSessionContext() {
            currentResourceId = -1L
            currentInitialIndex = 0
            currentOriginalPath = ""
            currentItemSourcePath = null
        }
    }

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        Timber.d("AudioPlaybackService: onCreate")

        // Create notification channel (required for Android 8+)
        MediaNotificationManager.createNotificationChannel(this)

        // S2810: keep the suppression flag current for onConnect. distinctUntilChanged so a no-op
        // settings emission never touches the volatile.
        serviceScope.launch {
            settingsRepository.getSettings()
                .map { it.suppressWearMediaTakeover }
                .distinctUntilChanged()
                .collect { suppressWearMediaTakeover = it }
        }
        broadcastEnd.watchSourceRemoval(serviceScope, ::currentStreamUrl) { endFailedPlayback() }

        // S0172: call startForeground immediately so the OS 5-second deadline never fires on
        // cold start (e.g. car media-button restart with no track loaded yet).
        val placeholderNotification = createAudioPlaceholderNotification(this)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            startForeground(
                MediaNotificationManager.NOTIFICATION_ID,
                placeholderNotification,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        } else {
            startForeground(MediaNotificationManager.NOTIFICATION_ID, placeholderNotification)
        }

        val audioAttributes = AudioAttributes.Builder()
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .setUsage(C.USAGE_MEDIA)
            .build()

        val wakeMode = if (checkSelfPermission(android.Manifest.permission.WAKE_LOCK)
            == PackageManager.PERMISSION_GRANTED
        ) {
            C.WAKE_MODE_LOCAL
        } else {
            C.WAKE_MODE_NONE
        }

        // Smart-mode loader policy: silent connectivity retries instead of fatal restarts.
        // The policy checks the setting at error time, so it is safe to attach unconditionally.
        networkMediaSourceFactory.setLoadErrorHandlingPolicy(
            RadioStreamBufferConfig.createLoadErrorHandlingPolicy(this)
        )
        val exoPlayer = ExoPlayer.Builder(this, createPlaybackRenderersFactory(this))
            .setMediaSourceFactory(networkMediaSourceFactory)
            .setLoadControl(RadioStreamBufferConfig.createLoadControl(this))
            .setAudioAttributes(audioAttributes, true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(wakeMode)
            .build()

        exoPlayer.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                Timber.d("AudioPlaybackService: playbackState=$playbackState")
                val p = player
                BackgroundPlaybackActivity.publish(
                    p != null && (p.isPlaying || (p.playWhenReady && playbackState == Player.STATE_BUFFERING))
                )
                when (playbackState) {
                    Player.STATE_ENDED -> if (
                        !judgeBroadcastStop(BroadcastStopSignal.StreamEnded) && !reconnectEndedLiveStream()
                    ) {
                        settleEndedTrack()
                    }
                    Player.STATE_READY -> {
                        // New track loaded - cancel auto-stop, start position save loop
                        liveWhilePlaying = isLiveOrDurationUnknown()
                        consecutiveSkipCount = 0
                        autoStopHandler.removeCallbacks(autoStopRunnable)
                        // S0172: begin periodic save once player is ready
                        player?.let { positionCoordinator.start(it) { currentOriginalPath.takeIf(String::isNotEmpty) } }
                        publishWidgetSnapshot()
                        recordCurrentStreamSuccess()
                        watchLeftBroadcast()
                    }
                    Player.STATE_BUFFERING -> {
                        // New track loading - cancel auto-stop; save loop starts on STATE_READY
                        autoStopHandler.removeCallbacks(autoStopRunnable)
                        publishWidgetSnapshot()
                    }
                    Player.STATE_IDLE -> {
                        positionCoordinator.stop()
                        AudioNowPlayingSnapshotStore.clear(this@AudioPlaybackService)
                    }
                }
                stallWatchdog.onPlaybackStateChanged(playbackState)
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                stallWatchdog.onPlaybackActivityChanged()
            }

            override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) {
                stallWatchdog.onPlaybackActivityChanged()
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int,
            ) = stallWatchdog.onPositionDiscontinuity(reason, newPosition.positionMs)

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                LoggingHelper.recordAudioServicePlayback(isPlaying)
                val p = player
                BackgroundPlaybackActivity.publish(
                    p != null && (isPlaying || (p.playWhenReady && p.playbackState == Player.STATE_BUFFERING))
                )
                if (isPlaying) {
                    listenClock.start()
                } else {
                    listenClock.stop()
                    // S0172: persist position on pause so it survives a kill
                    positionCoordinator.saveNow()
                }
                publishWidgetSnapshot()
            }

            override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
                publishWidgetSnapshot()
            }

            // S1142: live ICY now-playing. The service ExoPlayer is where the raw stream metadata
            // arrives (a MediaController does not receive it); push the parsed track into the current
            // MediaItem so the system notification / lock screen reflect it (research 02).
            override fun onMetadata(metadata: Metadata) {
                for (i in 0 until metadata.length()) {
                    val entry = metadata.get(i)
                    if (entry is IcyInfo) {
                        entry.title?.takeIf { it.isNotBlank() }?.let {
                            radioTrackInfo.onTrack()
                            icyMetadataUpdater.apply(player, it)
                        }
                    }
                }
            }

            override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                hasQueuedMedia = !timeline.isEmpty
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                // Multi-item playlists advance (AUTO) or repeat (REPEAT) without STATE_ENDED,
                // so settleEndedTrack only fires when a non-repeating queue ends.
                val completedNaturally = reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO ||
                    reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT
                if (completedNaturally && !liveWhilePlaying) {
                    statsSink.record(StatsEvent.View(ViewKind.AUDIO))
                }
                currentItemSourcePath =
                    mediaItem?.mediaMetadata?.extras?.getString(AudioServiceController.EXTRA_SOURCE_PATH)
                // S1142: a new station may legitimately repeat a previous track string - forget the last.
                icyMetadataUpdater.reset()
                radioTrackInfo.reset()
                val itemUrl = mediaItem?.localConfiguration?.uri?.toString()
                // S4609: an address swapped in for the same broadcast continues its outage, so its ladder stays.
                if (broadcastFailover.consumeSwap(itemUrl)) {
                    autoStopHandler.removeCallbacks(streamRetryRunnable)
                } else {
                    resetStreamRecovery(mediaItem)
                }
                if (broadcastFailover.isBroadcast(itemUrl)) {
                    broadcastFailover.startNetworkWatch(::onDefaultNetworkChanged)
                } else {
                    broadcastFailover.stopNetworkWatch()
                }
                stallWatchdog.onTrackChanged()
                publishWidgetSnapshot()
            }

            override fun onPlayerError(error: PlaybackException) {
                autoStopHandler.removeCallbacks(autoStopRunnable)
                val failedUrl = currentStreamUrl()
                if (BroadcastPlaybackPairs.isPasswordRefusal(error) && broadcastFailover.isLeftToService(failedUrl)) {
                    Timber.w("AudioPlaybackService: broadcast refused its password with no screen to ask from")
                    endFailedPlayback(notify = true)
                } else if (broadcastEnd.badStatusSignal(error)?.let(::judgeBroadcastStop) != true) {
                    handlePlaybackError(error, failedUrl)
                }
            }
        })

        exoPlayer.addAnalyticsListener(audioDiagListener)
        (getSystemService(AUDIO_SERVICE) as? AudioManager)
            ?.registerAudioDeviceCallback(audioDeviceCallback, autoStopHandler)

        player = exoPlayer

        val wrappedPlayer = AudioPlaybackForwardingPlayer(
            exoPlayer = exoPlayer,
            onStop = {
                cancelPendingStreamRetry()
                stallWatchdog.onTrackChanged()
                broadcastFailover.cancelResolution()
                broadcastEnd.cancel()
            },
            onPreviousNearStart = { pendingDirection = DIRECTION_PREV },
        )

        mediaSession = MediaSession.Builder(this, wrappedPlayer)
            .setCallback(AudioPlaybackSessionCallback(this) { suppressWearMediaTakeover })
            .setSessionActivity(createAudioResumePendingIntent(this))
            .build()
        setMediaNotificationProvider(MediaNotificationManager.createNotificationProvider(this))

        Timber.d("AudioPlaybackService: MediaSession created")
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? {
        return mediaSession
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_WIDGET_COMMAND) {
            AudioPlaybackCommandDispatcher.handleWidgetCommand(
                player,
                intent.getStringExtra(EXTRA_WIDGET_COMMAND),
                ::publishWidgetSnapshot,
            )
        }
        return super.onStartCommand(intent, flags, startId)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val currentPlayer = mediaSession?.player
        val noMedia = currentPlayer == null || !currentPlayer.playWhenReady || currentPlayer.mediaItemCount == 0
        val stoppedState = currentPlayer?.playbackState == Player.STATE_ENDED ||
            currentPlayer?.playbackState == Player.STATE_IDLE
        if (noMedia || stoppedState) {
            Timber.d("AudioPlaybackService: task removed, no active playback - stopping")
            stopSelf()
        }
        // If still playing, let the service continue in background
    }

    override fun onDestroy() {
        LoggingHelper.recordAudioServicePlayback(false)
        Timber.d("AudioPlaybackService: onDestroy")
        isRunning = false
        hasQueuedMedia = false
        BackgroundPlaybackActivity.publish(false)
        listenClock.stop()
        stallWatchdog.release()
        autoStopHandler.removeCallbacks(autoStopRunnable)
        autoStopHandler.removeCallbacks(streamRetryRunnable)

        // Capture position before player is released, then stop the save loop
        val p = player
        val path = currentOriginalPath.takeIf { it.isNotEmpty() }
        val finalPos = p?.currentPosition ?: -1L
        val finalDur = p?.duration ?: -1L
        positionCoordinator.stop()
        if (path != null && finalDur > 0 && finalPos >= 0) {
            // S0895: serviceScope.cancel() runs on the very next statement below, which would
            // cancel a coroutine launched on serviceScope before the IO dispatcher even starts it -
            // the destroy-edge save was dead in practice. A dedicated scope (not GlobalScope - Rule
            // 19) survives that cancel(); it cancels itself once the write completes or fails.
            val finalSaveScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            finalSaveScope.launch {
                try {
                    playbackPositionRepository.savePosition(path, finalPos, finalDur)
                } catch (e: Exception) {
                    e.errorUnlessCancellation("AudioPlaybackService: onDestroy save position failed")
                } finally {
                    finalSaveScope.cancel()
                }
            }
        }
        serviceScope.cancel()
        AudioNowPlayingSnapshotStore.clear(this)
        clearSessionContext()

        (getSystemService(AUDIO_SERVICE) as? AudioManager)
            ?.unregisterAudioDeviceCallback(audioDeviceCallback)
        p?.removeAnalyticsListener(audioDiagListener)
        broadcastFailover.closeBridgeOf(currentStreamUrl())
        broadcastFailover.release()
        broadcastEnd.release()
        mediaSession?.run {
            player.release()
            release()
        }
        mediaSession = null
        player = null
        super.onDestroy()
    }

    // Parsing (3xxx) and decoding (4xxx) errors are intrinsic to a single file's bytes/format, so the
    // track can be skipped. IO/runtime errors (e.g. evicted cache -> FILE_NOT_FOUND) may affect the whole
    // session and keep the stop behavior. See S0413 research/01.
    private fun PlaybackException.isSkippable(): Boolean =
        errorCode in 3000..4999 || cause is StuckPlayerException

    private fun handlePlaybackError(error: PlaybackException, failedUrl: String?) {
        val left = broadcastFailover.isLeftToService(failedUrl)
        val handled = broadcastEnd.handleFinalRefusal(
            failedUrl,
            error,
            left,
            { r, c -> forwardStreamFailure(r, failedUrl, c) },
            ::endFailedPlayback,
        )
        if (!handled) {
            val p = player
            // STREAM-BANK 2.10 section 2.5: this process owns the player, so the status and the certificate
            // verdict are read here; the controller's copy of the error has lost both.
            val failure = StreamPlaybackFailureReader.read(error)
            // Asked only when a player is alive: the policy spends an attempt when it answers
            // with a retry, and there would be nothing left to reconnect.
            val retryDecision = if (p == null) {
                StreamServiceRetryDecision.Ignore
            } else {
                streamRetryPolicy.onFailure(failure, SystemClock.elapsedRealtime())
            }
            if (retryDecision is StreamServiceRetryDecision.RetryAfter) {
                scheduleStreamRetry(retryDecision.delayMs)
                return
            }
            val skippableInQueue = p != null && error.isSkippable()
            val canAdvance = p?.let { it.hasNextMediaItem() && consecutiveSkipCount < it.mediaItemCount } == true
            if (p != null && skippableInQueue && canAdvance) {
                // Per-file parsing/decoding error in a playlist: skip the bad track and continue.
                consecutiveSkipCount++
                Timber.w(error, "AudioPlaybackService: skippable source error - advancing to next track")
                showSkipMessage(currentItemDisplayName(p))
                p.seekToNextMediaItem()
                p.prepare()
                return
            }
            // Fatal error, single file, or the whole queue failed in a row. A cache eviction
            // (FILE_NOT_FOUND, 2xxx) lands here on purpose so a genuine session failure is not masked.
            val wholeQueueFailed = p != null && p.mediaItemCount > 1 && consecutiveSkipCount >= p.mediaItemCount
            if (skippableInQueue && wholeQueueFailed) {
                Toast.makeText(
                    this@AudioPlaybackService,
                    getString(R.string.s0413_audio_queue_unplayable),
                    Toast.LENGTH_SHORT
                ).show()
            }
            val reason = failure.toReason()
            val code = StreamFailureCode.fromFailure(failure)
            if (reason == StreamFailureReason.UNTRUSTED_CERTIFICATE) {
                // Classified and shown to the user as its own dialog: an expected outcome, not a defect, so no stack.
                Timber.w(
                    "AudioPlaybackService: stream certificate not trusted - stopping service (%s)",
                    error.errorCodeName,
                )
            } else {
                Timber.e(error, "AudioPlaybackService: fatal playback error - stopping service")
            }
            forwardStreamFailure(reason, failedUrl, code)
            endFailedPlayback(notify = broadcastFailover.isLeftToService(failedUrl))
        }
    }

    private fun currentStreamUrl(): String? = player?.currentMediaItem?.localConfiguration?.uri?.toString()

    /**
     * STREAM-BANK 2.10 section 2.5: the screen surfaces a failure the service ended on at once, in the
     * service's words, instead of waiting for its tolerance timer. Sent before the queue is cleared so the
     * controller can still match the url to its station.
     */
    private fun forwardStreamFailure(
        reason: StreamFailureReason,
        failedUrl: String?,
        code: StreamFailureCode? = null,
    ) {
        val url = failedUrl ?: return
        mediaSession?.broadcastCustomCommand(StreamFailureSignal.command, StreamFailureSignal.args(reason, url, code))
    }

    /**
     * S4609: every fatal end of the session. `stopSelf` does not destroy a service while a controller is still
     * bound, so the queue is emptied first - an empty timeline is what takes the media notification and the
     * transport down. [notify] leaves the one notification that sends a broadcast left here to the Streams screen.
     * [ended] - decided, or read from a removal the directory made while it played (LIVE-BROADCAST item U) - words
     * that notification as an end and leaves the record the Streams screen shows its ended dialog from.
     */
    private fun endFailedPlayback(notify: Boolean = false, ended: Boolean = false) {
        val endedUrl = currentStreamUrl()
        val channelTitle = broadcastFailover.channelTitleOf(endedUrl)
        val asEnded = channelTitle != null && (ended || (notify && broadcastEnd.removedAtFailure()))
        if (asEnded) broadcastEnd.recordEnded(endedUrl)
        broadcastEnd.cancel()
        cancelPendingStreamRetry()
        stallWatchdog.onTrackChanged()
        broadcastFailover.cancelResolution()
        broadcastFailover.closeBridgeOf(endedUrl)
        player?.let {
            it.playWhenReady = false
            it.stop()
            it.clearMediaItems()
        }
        AudioNowPlayingSnapshotStore.clear(this)
        if ((notify || asEnded) && channelTitle != null) broadcastStoppedNotifier.show(channelTitle, ended = asEnded)
        stopSelf()
    }

    /** A broadcast left here delivers again: its directory entry is watched, a removal held while it plays. */
    private fun watchLeftBroadcast() {
        val playedUrl = currentStreamUrl() ?: return
        if (!broadcastFailover.isLeftToService(playedUrl)) return
        broadcastEnd.watch(serviceScope, playedUrl) {
            if (currentStreamUrl() == playedUrl) endFailedPlayback(notify = true, ended = true)
        }
    }

    /**
     * LIVE-BROADCAST item T: a broadcast left here that stopped after it played gets the one after-end reconnect
     * instead of the ladder. False for anything else, which keeps today's handling.
     */
    private fun judgeBroadcastStop(signal: BroadcastStopSignal): Boolean {
        val playedUrl = currentStreamUrl()
            ?.takeIf {
                (it == streamPlayCountedUrl || broadcastEnd.isFinalStop(signal)) &&
                    broadcastFailover.isLeftToService(it)
            }
            ?: return false
        cancelPendingStreamRetry()
        return broadcastEnd.judge(serviceScope, playedUrl, signal) { applyBroadcastEnd(playedUrl, it) }
    }

    private fun applyBroadcastEnd(playedUrl: String, decision: BroadcastEndDecision) {
        Timber.i("AudioPlaybackService: broadcast stop decided - %s", decision)
        val p = player
        // Paused, stopped or switched while the question ran: the answer is about something no longer playing.
        if (p == null || !p.playWhenReady || currentStreamUrl() != playedUrl) return
        when (decision) {
            BroadcastEndDecision.Ended -> endFailedPlayback(notify = true, ended = true)
            is BroadcastEndDecision.Reconnect ->
                applyBroadcastOutcome(playedUrl, AudioServiceBroadcastFailoverManager.Outcome.Playable(decision.url))
            BroadcastEndDecision.LostConnection -> {
                val retry = streamRetryPolicy.onFailure(StreamEndedRule.CONNECTION_LOST, SystemClock.elapsedRealtime())
                if (retry is StreamServiceRetryDecision.RetryAfter) {
                    scheduleStreamRetry(retry.delayMs)
                } else {
                    endFailedPlayback(notify = true)
                }
            }
        }
    }

    /** S4609: a different default network makes the LAN address of a broadcast left here a guess; ask again. */
    private fun onDefaultNetworkChanged() {
        val playedUrl = currentStreamUrl()
        if (player?.playWhenReady == true && broadcastFailover.isLeftToService(playedUrl) && playedUrl != null) {
            Timber.i("AudioPlaybackService: default network changed - resolving the broadcast again")
            broadcastFailover.reresolve(serviceScope, playedUrl) { applyBroadcastOutcome(playedUrl, it) }
        }
    }

    private fun applyBroadcastOutcome(resolvedFor: String, outcome: AudioServiceBroadcastFailoverManager.Outcome) {
        val p = player
        // Paused, stopped or switched while the resolution ran: the answer is about something no longer playing.
        if (p == null || !p.playWhenReady || currentStreamUrl() != resolvedFor) return
        when (outcome) {
            is AudioServiceBroadcastFailoverManager.Outcome.Refused -> endFailedPlayback(notify = true)
            is AudioServiceBroadcastFailoverManager.Outcome.Playable -> {
                if (outcome.url != resolvedFor) {
                    p.currentMediaItem?.buildUpon()?.setUri(outcome.url)?.build()?.let(p::setMediaItem)
                } else if (p.playbackState == Player.STATE_ENDED) {
                    // Media3 ignores prepare() outside STATE_IDLE, and an ended player would resume at its end.
                    p.stop()
                    p.seekToDefaultPosition()
                }
                p.prepare()
                p.playWhenReady = true
            }
        }
    }

    private fun scheduleStreamRetry(delayMs: Long) {
        autoStopHandler.removeCallbacks(streamRetryRunnable)
        autoStopHandler.postDelayed(streamRetryRunnable, delayMs)
    }

    private fun isLiveOrDurationUnknown(): Boolean {
        val p = player ?: return false
        return p.isCurrentMediaItemLive || p.duration == C.TIME_UNSET
    }

    /**
     * A live stream whose server closed the response cleanly ends here with no player error, so the
     * retry ladder never runs. The rule separates it from a track that finished; on a reconnect it is
     * fed to the ladder as a lost connection. False leaves the end-of-track path to the caller: a
     * rejected ladder (a stream outside the catalog past its connect window) must still stop the service.
     */
    private fun reconnectEndedLiveStream(): Boolean {
        val streamUrl = player?.currentMediaItem?.localConfiguration?.uri?.toString()
        val outcome = if (streamUrl == null) {
            StreamEndedOutcome.SETTLE
        } else {
            StreamEndedRule.decide(
                isBroadcast = BroadcastPlaybackSessions.forUrl(streamUrl) != null,
                hasPlayed = streamPlayCountedUrl == streamUrl,
                wasLiveOrDurationUnknown = liveWhilePlaying,
            )
        }
        val decision = if (outcome == StreamEndedOutcome.RECONNECT) {
            streamRetryPolicy.onFailure(StreamEndedRule.CONNECTION_LOST, SystemClock.elapsedRealtime())
        } else {
            StreamServiceRetryDecision.Ignore
        }
        if (decision is StreamServiceRetryDecision.RetryAfter) {
            Timber.d("AudioPlaybackService: live stream closed by server, reconnecting in ${decision.delayMs}ms")
            scheduleStreamRetry(decision.delayMs)
        }
        return decision is StreamServiceRetryDecision.RetryAfter
    }

    private fun settleEndedTrack() {
        // Don't stopSelf immediately - give Activity time to load next track.
        // If no new track starts within AUTO_STOP_DELAY_MS, stop the service.
        Timber.d("AudioPlaybackService: playback ended, scheduling auto-stop in ${AUTO_STOP_DELAY_MS}ms")
        // S0473: one audio track listened to the end. Listen time is accrued separately
        // via the listen clock (StatsEvent.PlaybackTime), so this only bumps the count and
        // must not also report a duration or the player time would be double-counted.
        statsSink.record(StatsEvent.View(ViewKind.AUDIO))
        // S0172: stop save loop and persist final position before track ends
        positionCoordinator.stop()
        positionCoordinator.saveNow()
        AudioNowPlayingSnapshotStore.clear(this)
        autoStopHandler.removeCallbacks(autoStopRunnable)
        autoStopHandler.postDelayed(autoStopRunnable, AUTO_STOP_DELAY_MS)
    }

    // Unconditional: Handler.hasCallbacks is API 29, and with no outage in flight the reconnect
    // window is already unstamped, so dropping it again changes nothing.
    private fun cancelPendingStreamRetry() {
        autoStopHandler.removeCallbacks(streamRetryRunnable)
        streamRetryPolicy.onRetryDropped()
    }

    private fun retryCurrentStream() {
        val currentPlayer = player ?: return
        when {
            // S1291: the user paused while the retry was pending - reconnecting would resurrect
            // playback behind their back (and re-arm playWhenReady, which also blocks swipe-away).
            !currentPlayer.playWhenReady -> {
                Timber.d("AudioPlaybackService: stream retry dropped - playback paused")
                streamRetryPolicy.onRetryDropped()
            }
            streamRetryPolicy.onRetryDue(SystemClock.elapsedRealtime()) is StreamServiceRetryDecision.GiveUp -> {
                Timber.w("AudioPlaybackService: stream unreachable - stopping service instead of retrying")
                forwardStreamFailure(
                    StreamFailureReason.UNREACHABLE,
                    currentStreamUrl(),
                    StreamFailureCode.UNREACHABLE,
                )
                endFailedPlayback(notify = broadcastFailover.isLeftToService(currentStreamUrl()))
            }
            broadcastFailover.isLeftToService(currentStreamUrl()) -> {
                val playedUrl = currentStreamUrl().orEmpty()
                broadcastFailover.reresolve(serviceScope, playedUrl) { applyBroadcastOutcome(playedUrl, it) }
            }
            else -> {
                // Media3 ignores prepare() outside STATE_IDLE, and an ended player would resume at its end.
                if (currentPlayer.playbackState == Player.STATE_ENDED) {
                    currentPlayer.stop()
                    currentPlayer.seekToDefaultPosition()
                }
                currentPlayer.prepare()
                currentPlayer.playWhenReady = true
            }
        }
    }

    private fun resetStreamRecovery(mediaItem: MediaItem?) {
        autoStopHandler.removeCallbacks(streamRetryRunnable)
        liveWhilePlaying = false
        val streamUrl = mediaItem?.localConfiguration?.uri?.toString()
        streamRetryPolicy.onStreamChanged(SystemClock.elapsedRealtime(), streamUrl)
        streamPlayCountedUrl = null
        if (streamUrl == null) return
        serviceScope.launch {
            streamRetryPolicy.onKnownPlayedBefore(
                streamSourceRepository.getByUrl(streamUrl)?.lastPlayedAt != null,
                streamUrl,
            )
        }
    }

    private fun recordCurrentStreamSuccess() {
        val streamUrl = player?.currentMediaItem?.localConfiguration?.uri?.toString() ?: return
        streamRetryPolicy.onStreamReady()
        // S1536: READY repeats after every rebuffer and reconnect, which for a live stream is routine,
        // so the play counter fires on the first READY of this listening session only. The bullet and
        // the last-played stamp still refresh on every READY, as they did before.
        val firstReady = streamPlayCountedUrl != streamUrl
        streamPlayCountedUrl = streamUrl
        // S4609: a broadcast plays a resolved address the catalog does not hold, yet its row is a catalog stream;
        // without the window its first lost link after the connect window took the fatal path.
        if (broadcastFailover.isBroadcast(streamUrl)) streamRetryPolicy.onCatalogStreamPlaying()
        serviceScope.launch {
            val source = streamSourceRepository.getByUrl(streamUrl) ?: return@launch
            // S1291: only a catalog stream earns the reconnect window. Setting this for every media
            // item made an ordinary file (e.g. FILE_NOT_FOUND after cache eviction) retry forever
            // instead of taking the fatal-error path that stops the service.
            streamRetryPolicy.onCatalogStreamPlaying(streamUrl)
            if (source.mediaKind == STREAM_KIND_AUDIO) radioTrackInfo.onRadioReady(streamUrl)
            if (firstReady) {
                // S1536: the use case owns the StreamPlayed statistic; going to the repository direct
                // is what left background radio out of the "streams played" count entirely.
                recordStreamPlayOutcome.recordPlaySuccess(source.id)
            } else {
                streamSourceRepository.recordPlayOutcome(source.id, STREAM_OUTCOME_OK)
                streamSourceRepository.markPlayed(source.id, System.currentTimeMillis())
            }
        }
    }

    private fun currentItemDisplayName(p: Player): String {
        val item = p.currentMediaItem
        val title = p.mediaMetadata.title?.toString()
            ?: item?.mediaMetadata?.title?.toString()
        if (!title.isNullOrBlank()) return title
        val uri = item?.localConfiguration?.uri?.toString().orEmpty()
        return uri.substringAfterLast('/').substringBeforeLast('.')
    }

    private fun showSkipMessage(fileName: String) = skipToastHelper.showSkipMessage(fileName)

    // ────────────────────────────────────────────────────────────────────────

    /**
     * R2 bridge: single entry point for all command-driven playback actions.
     * Routes any [com.sza.fastmediasorter.domain.input.CommandId] value to the
     * corresponding player operation. Called by Phase 06 settings UI (binding test)
     * and externally triggered media actions so every entry point shares one code path.
     */
    fun dispatchCommand(commandId: String) =
        AudioPlaybackCommandDispatcher.dispatch(player, commandId, ::publishWidgetSnapshot)

    private fun publishWidgetSnapshot() =
        AudioPlaybackWidgetSnapshotPublisher.publish(this, player, currentOriginalPath, currentResourceId)

    /**
     * Prepares and starts playback of an audio file.
     * Called internally when the service is started with a media URI.
     */
    fun playAudio(uri: Uri) {
        val currentPlayer = player ?: return
        Timber.d("AudioPlaybackService: playAudio uri=$uri")
        val mediaItem = MediaItem.fromUri(uri)
        currentPlayer.setMediaItem(mediaItem)
        currentPlayer.repeatMode = Player.REPEAT_MODE_OFF // Play once and stop
        currentPlayer.prepare()
        currentPlayer.play()
    }

    /**
     * Prepares a playlist of audio files and starts from given index.
     */
    fun playAudioPlaylist(uris: List<Uri>, startIndex: Int = 0) {
        val currentPlayer = player ?: return
        Timber.d("AudioPlaybackService: playAudioPlaylist size=${uris.size}, startIndex=$startIndex")
        val mediaItems = uris.map { MediaItem.fromUri(it) }
        currentPlayer.setMediaItems(mediaItems, startIndex, C.TIME_UNSET)
        currentPlayer.repeatMode = Player.REPEAT_MODE_ALL // Loop audio playlist
        currentPlayer.prepare()
        currentPlayer.play()
    }

    override fun onBind(intent: Intent?): IBinder? {
        Timber.d("AudioPlaybackService: onBind")
        return super.onBind(intent)
    }
}
