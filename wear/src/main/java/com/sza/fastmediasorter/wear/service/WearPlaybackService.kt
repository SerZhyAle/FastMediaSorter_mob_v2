package com.sza.fastmediasorter.wear.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import androidx.annotation.OptIn
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.sza.fastmediasorter.wear.R
import com.sza.fastmediasorter.wear.core.notification.NotificationIcons
import com.sza.fastmediasorter.wear.core.notification.WearNotificationIds
import com.sza.fastmediasorter.wear.domain.model.WearBroadcastPlayback
import com.sza.fastmediasorter.wear.domain.model.WearBroadcastRoute
import com.sza.fastmediasorter.wear.domain.model.WearMediaFile
import com.sza.fastmediasorter.wear.domain.model.normalizeWearStreamUrl
import com.sza.fastmediasorter.wear.domain.playback.BackgroundPlaybackActivity
import com.sza.fastmediasorter.wear.domain.playback.NetworkAudioCopy
import com.sza.fastmediasorter.wear.domain.playback.NetworkAudioCopyManager
import com.sza.fastmediasorter.wear.domain.playback.WEAR_PLAYBACK_STALL_TIMEOUT_MS
import com.sza.fastmediasorter.wear.domain.playback.WEAR_PLAYER_STUCK_BUFFERING_TIMEOUT_MS
import com.sza.fastmediasorter.wear.domain.playback.WearBackgroundSession
import com.sza.fastmediasorter.wear.domain.playback.WearBackgroundSessionState
import com.sza.fastmediasorter.wear.domain.playback.WearElapsedCarry
import com.sza.fastmediasorter.wear.domain.playback.WearPlaybackStallPolicy
import com.sza.fastmediasorter.wear.domain.playback.WearPlaybackStallWatchdog
import com.sza.fastmediasorter.wear.domain.playback.WearStreamFailure
import com.sza.fastmediasorter.wear.domain.repository.PlaybackSetManager
import com.sza.fastmediasorter.wear.domain.repository.WearNetworkChannelMonitor
import com.sza.fastmediasorter.wear.domain.repository.WearNowPlayingRepository
import com.sza.fastmediasorter.wear.domain.usecase.PublishPlaybackStateUseCase
import com.sza.fastmediasorter.wear.domain.usecase.WalkWearBroadcastEndpointsUseCase
import com.sza.fastmediasorter.wear.service.helpers.WearBackgroundTrackManager
import com.sza.fastmediasorter.wear.service.helpers.WearHandedPlayer
import com.sza.fastmediasorter.wear.service.helpers.WearPlaybackSetPlayer
import com.sza.fastmediasorter.wear.service.helpers.WearPlayerHandoff
import com.sza.fastmediasorter.wear.ui.player.common.NOW_PLAYING_AUDIO_MIME
import com.sza.fastmediasorter.wear.ui.player.common.PlaybackProgressTicker
import com.sza.fastmediasorter.wear.ui.player.common.resolveNowPlayingFileTarget
import com.sza.fastmediasorter.wear.ui.player.common.streamFailure
import com.sza.fastmediasorter.wear.ui.player.common.wearPlaybackStatePayload
import com.sza.fastmediasorter.wear.ui.player.helpers.BroadcastEndpointWalkManager
import com.sza.fastmediasorter.wear.ui.player.helpers.NetworkAudioTrackManager
import com.sza.fastmediasorter.wear.ui.player.helpers.StreamPlaybackSessionFactory
import com.sza.fastmediasorter.wear.ui.player.helpers.toPlayerItem
import com.sza.fastmediasorter.wear.ui.player.helpers.toPlayerMetadata
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

/** The typed startForeground overload does not exist below API 29; there the type is simply absent. */
private const val FOREGROUND_SERVICE_TYPE_NONE = 0

/**
 * S2166: owner of the watch's playback session (ADR-2).
 *
 * The player screen starts and stops this service by intent and never binds to it, so minimizing the
 * app cannot end playback that is still audible - a ViewModel-owned player is destroyed by both
 * gestures the owner distinguishes, and only one of them is meant to stop the sound.
 *
 * The player here has exactly one owner, which is what separates it from the process-lived singleton
 * S0725 rejected: that one was shared between two screens and neither could safely release it. A
 * session handed over by the screen brings the screen's running player with it (FMSAND-6161), and a
 * returning screen takes that player back through [WearPlayerHandoff]; whatever player is still held
 * here at the end is released in [onDestroy].
 *
 * Notification content and the session's controls are Media3's, not hand-built (ADR-3) - only the
 * channel and the notification id are ours, the id coming from [WearNotificationIds] so the choice is
 * visible beside every other notification this module can post.
 */
@AndroidEntryPoint
@OptIn(UnstableApi::class)
class WearPlaybackService : MediaSessionService() {

    @Inject
    lateinit var streamPlaybackSessionFactory: StreamPlaybackSessionFactory

    @Inject
    lateinit var backgroundSessionState: WearBackgroundSessionState

    @Inject
    lateinit var playbackSetManager: PlaybackSetManager

    @Inject
    lateinit var publishPlaybackStateUseCase: PublishPlaybackStateUseCase

    @Inject
    lateinit var nowPlayingRepository: WearNowPlayingRepository

    @Inject
    lateinit var walkBroadcastEndpoints: WalkWearBroadcastEndpointsUseCase

    @Inject
    lateinit var networkChannelMonitor: WearNetworkChannelMonitor

    @Inject
    lateinit var networkAudioCopies: NetworkAudioCopyManager

    @Inject
    lateinit var playerHandoff: WearPlayerHandoff

    private var player: ExoPlayer? = null

    /** The screen took the running player back: the sound goes on there, so its flag is not this service's to clear. */
    private var playerGivenBack = false
    private val giveBack: () -> WearHandedPlayer? = { giveBackPlayer() }

    /**
     * FMSAND-4490, FMSAND-5579: owns the growing copy and prefetch for network audio tracks and routes
     * background NEXT/PREVIOUS through the same copy path as the audio screen.
     */
    private var trackManager: WearBackgroundTrackManager? = null

    /** Preserved across NEXT/PREVIOUS on a direct stream set; null for local and copied network files. */
    private var currentStreamMediaKind: String? = null

    /** Normalized catalog stream URL for the active stream session; null for files and ephemeral streams. */
    private var currentStreamChannelUrl: String? = null

    /**
     * S4902: the broadcast endpoint playing now, null for anything else. With one held, a failure or an end walks
     * the broadcast's endpoints (LIVE-BROADCAST 12, DEVICE-EXCHANGE 7.7) instead of ending the session, because a
     * screen that went dark is the common way to listen and a link blip must not end it.
     */
    private var broadcastRoute: WearBroadcastRoute? = null

    /** DEVICE-EXCHANGE item DY: only a walk after a broadcast that sounded asks the after-end reconnect. */
    private var broadcastPlayed = false

    /** Built with the first broadcast, so a file or a cast never starts the network collector it carries. */
    private var broadcastWalk: BroadcastEndpointWalkManager? = null
    private var mediaSession: MediaSession? = null
    private var isStopping = false

    /**
     * The hold outlives the screen that opened the stream, so it hangs on the service's own scope and
     * dies with [onDestroy] - the whole point of the hand-off is that the ViewModel's scope is gone.
     */
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /**
     * The channel notice is a line of text on the player screen and this service has no screen, so it
     * is dropped here rather than routed: the screen keeps drawing its own while it is open.
     */
    private val streamPlaybackSession by lazy {
        streamPlaybackSessionFactory.create(scope = serviceScope, onChannelReason = { })
    }

    /**
     * The published position is what a returning screen resumes from, so it is pumped while the sound
     * moves rather than written once at the hand-off - the same pump both player screens run.
     */
    private var progressTicker: PlaybackProgressTicker? = null

    /** FMSAND-6099: the carry of the live item at [carryUri]; null while a seekable item plays. */
    private var elapsedCarry: WearElapsedCarry? = null
    private var carryUri: String? = null

    /**
     * S2848: the only teardown path for a session that wants to play and makes no sound. The three
     * paths below it - ended/idle, an explicit pause, the task being removed - all leave that state
     * running, which is what emptied the battery overnight.
     */
    private var stallWatchdog: WearPlaybackStallWatchdog? = null

    private val trackHost = object : WearBackgroundTrackManager.Host {
        override fun onStartWaiting(file: WearMediaFile, sourceId: String) {
            val exoPlayer = player ?: return
            exoPlayer.stop()
            exoPlayer.clearMediaItems()
            backgroundSessionState.start(
                WearBackgroundSession(
                    fileId = file.id,
                    mediaUri = file.uri.toString(),
                    streamMediaKind = null,
                    positionMs = 0L,
                    isPlaying = true,
                    networkSourceId = sourceId
                )
            )
            updateStallWatch()
        }

        override fun onPlayDirect(file: WearMediaFile) {
            val exoPlayer = player ?: return
            exoPlayer.setMediaItem(file.uri.toPlayerItem(file.toPlayerMetadata()))
            exoPlayer.prepare()
            exoPlayer.play()
        }

        override fun onPlayNetworkCopy(file: WearMediaFile, copy: NetworkAudioCopy, sourceId: String) {
            val exoPlayer = player ?: return
            if (isStopping) {
                return
            }
            val mediaItem = Uri.parse(copy.mediaUri).toPlayerItem(file.toPlayerMetadata(), copy)
            exoPlayer.playWhenReady = true
            exoPlayer.setMediaItem(mediaItem)
            exoPlayer.prepare()
            updateStallWatch()
        }

        override fun onLoadFailed(file: WearMediaFile, error: Throwable) {
            Timber.w(
                error,
                "WearPlaybackService: failed to open network track %s, ending the background session",
                file.name
            )
            stopPlaybackAndSelf()
        }
    }

    /**
     * Stops the service the moment the sound stops, rather than waiting for the system to reclaim it.
     * Strategic §7 names a notification outliving its sound as a risk to design against: an idle or
     * ended player still holding a media notification tells the owner the watch is playing when it is
     * not, and the notification carries controls that would then do nothing.
     */
    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            if (broadcastRoute != null) {
                onBroadcastPlaybackState(playbackState)
            } else if (trackManager?.isWaitingForNetworkTrack == true) {
                updateStallWatch()
                return
            } else if (playbackState == Player.STATE_ENDED || playbackState == Player.STATE_IDLE) {
                stopPlaybackAndSelf()
                return
            }
            updateStallWatch()
        }

        /**
         * FMSAND-5579: tapping pause in the notification while waiting for a network track's first bytes
         * (or while buffering) never fires onIsPlayingChanged because isPlaying was already false.
         */
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (!playWhenReady && (trackManager?.isWaitingForNetworkTrack == true || player?.isPlaying != true)) {
                stopPlaybackAndSelf()
                return
            }
            updateStallWatch()
        }

        /**
         * S2848: a stream error that Media3 does not consider fatal never reaches STATE_IDLE, so
         * without its own exit it was left to the retry loop. The watchdog would catch it as a stall
         * anyway; ending here means the battery does not pay for the timeout first.
         */
        override fun onPlayerError(error: PlaybackException) {
            if (broadcastRoute != null) {
                Timber.w(error, "WearPlaybackService: broadcast endpoint failed, walking on")
                walkBroadcast(error.streamFailure())
                return
            }
            Timber.w(error, "WearPlaybackService: playback error, ending the background session")
            stopPlaybackAndSelf()
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            val itemUri = mediaItem?.localConfiguration?.uri?.toString()
            trackManager?.onPlayerItemChanged(itemUri)
            val file = playbackSetManager.currentSet.value?.current
            // S4902: a broadcast is outside the set, and a walk's own item swap must not rename its session.
            if (file != null && mediaItem != null && broadcastRoute == null) {
                if (currentStreamMediaKind != null && currentStreamChannelUrl != null) {
                    currentStreamChannelUrl = normalizeWearStreamUrl(file.uri.toString())
                }
                // The handed-off item reports its own transition here and keeps its carry; another station starts over.
                if (itemUri != carryUri) {
                    carryUri = itemUri
                    elapsedCarry = WearElapsedCarry().takeIf { currentStreamMediaKind != null }
                }
                backgroundSessionState.start(
                    WearBackgroundSession(
                        fileId = file.id,
                        // FMSAND-4490: what plays, not what was browsed. For a network file the two differ, and the
                        // returning screen finds the copy by this address.
                        mediaUri = itemUri ?: file.uri.toString(),
                        streamMediaKind = currentStreamMediaKind,
                        positionMs = 0L,
                        isPlaying = player?.playWhenReady == true,
                        networkSourceId = trackManager?.networkSourceId,
                        streamChannelUrl = currentStreamChannelUrl,
                        elapsedCarry = elapsedCarry
                    )
                )
            }
            publishPlaybackState(player?.isPlaying == true)
        }

        /**
         * Strategic §7 asks for the wide channel to go back on a pause rather than only on a stop, so
         * a paused stream costs no more radio than a stopped one while the session stays resumable.
         */
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying) {
                streamPlaybackSession.withWideChannel()
                progressTicker?.start()
            } else {
                streamPlaybackSession.stop()
                progressTicker?.stop()
                if (trackManager?.isWaitingForNetworkTrack != true && player?.playWhenReady != true) {
                    stopPlaybackAndSelf()
                    return
                }
            }
            updateStallWatch()
            backgroundSessionState.updateProgress(currentPositionMs(), isPlaying)
            publishPlaybackState(isPlaying)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        setMediaNotificationProvider(
            DefaultMediaNotificationProvider.Builder(this)
                .setNotificationId(WearNotificationIds.BACKGROUND_PLAYBACK)
                .setChannelId(CHANNEL_ID)
                .build()
        )
        val exoPlayer = buildPlayer()
        player = exoPlayer
        progressTicker = createProgressTicker(exoPlayer)
        val backgroundTracks = WearBackgroundTrackManager(
            scope = serviceScope,
            playbackSetManager = playbackSetManager,
            networkTrack = NetworkAudioTrackManager(networkAudioCopies),
            host = trackHost
        )
        trackManager = backgroundTracks
        stallWatchdog = WearPlaybackStallWatchdog(
            scope = serviceScope,
            stallTimeoutMs = WEAR_PLAYBACK_STALL_TIMEOUT_MS,
            progressMark = { trackManager?.copiedBytes ?: 0L }
        ) {
            Timber.w(
                "WearPlaybackService: no sound for %d ms, ending the background session",
                WEAR_PLAYBACK_STALL_TIMEOUT_MS
            )
            stopPlaybackAndSelf()
        }
        // The session sees the set-aware wrapper, the service keeps the raw player: only the wrapper
        // can answer NEXT and PREVIOUS on a one-item player, and only the raw one can be released.
        attachMediaSession(exoPlayer)
        // Before any item loads: a foreground service that has not posted its notification within the
        // platform's window is killed, and loading the first item is exactly what can outlast it.
        startInForeground()
        registerHandoff()
    }

    private fun registerHandoff() {
        playerHandoff.register(giveBack)
    }

    private fun createProgressTicker(exoPlayer: ExoPlayer) =
        PlaybackProgressTicker(serviceScope, exoPlayer) { position ->
            backgroundSessionState.updateProgress(position, exoPlayer.isPlaying)
        }

    private fun attachMediaSession(exoPlayer: ExoPlayer) {
        val setPlayer = WearPlaybackSetPlayer(
            exoPlayer,
            playbackSetManager,
            onSelectFile = trackManager?.let { it::playFile }
        )
        val existing = mediaSession
        if (existing != null) {
            existing.player = setPlayer
            return
        }
        val created = MediaSession.Builder(this, setPlayer).build()
        mediaSession = created
        if (!isSessionAdded(created)) {
            addSession(created)
        }
    }

    /**
     * START_NOT_STICKY: a service the platform restarts arrives with a null intent and an empty
     * player, so there is nothing to resume. Restarting it would only raise a playback notification
     * over a player that is playing nothing.
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_START -> startHandedOffItem(intent)
            ACTION_STOP -> stopPlaybackAndSelf()
            else -> Timber.w("WearPlaybackService started with an unknown action: %s", intent?.action)
        }
        return START_NOT_STICKY
    }

    /**
     * The screen hands over what it was already playing, so the item arrives resolved - a cached copy
     * for a downloaded network file, the stream uri for a direct one - and the position comes with it.
     * Resolving the item here instead would make the service repeat the screen's whole download branch.
     */
    private fun startHandedOffItem(intent: Intent) {
        val uri = intent.getStringExtra(EXTRA_MEDIA_URI)
        val playerOffered = intent.getBooleanExtra(EXTRA_PLAYER_OFFERED, false)
        val handed = if (!uri.isNullOrBlank() && playerOffered) playerHandoff.withdraw() else null
        when {
            uri.isNullOrBlank() -> {
                Timber.w("WearPlaybackService: START carried no media uri, nothing to play")
                if (isStopping) {
                    startInForeground()
                    isStopping = false
                }
                stopPlaybackAndSelf()
            }
            playerOffered && handed == null -> stopForWithdrawnOffer()
            else -> startResolvedHandedOffItem(intent, uri, handed)
        }
    }

    private fun stopForWithdrawnOffer() {
        // The screen came back before this start arrived and is playing again: stop without clearing nowPlaying.
        Timber.d("WearPlaybackService: offered player already reclaimed by screen, stopping service")
        if (isStopping) {
            startInForeground()
        }
        isStopping = true
        playerGivenBack = true
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun startResolvedHandedOffItem(intent: Intent, uri: String, handed: WearHandedPlayer?) {
        if (isStopping) {
            isStopping = false
            playerGivenBack = false
            startInForeground()
        }
        // A handed title names an item outside the playback set - a cast broadcast - so the set's current file,
        // whatever it is, must not lend it a title or artwork.
        val handedTitle = intent.getStringExtra(EXTRA_TITLE)
        val file = if (handedTitle == null) playbackSetManager.currentSet.value?.current else null
        val networkSourceId = intent.getStringExtra(EXTRA_NETWORK_SOURCE_ID)
        val copy = trackManager?.onHandedOffItem(uri, networkSourceId, file)
        val handedBroadcast = backgroundSessionState.takeHandedBroadcast(uri)
        broadcastWalk?.cancel()
        broadcastRoute = handedBroadcast?.route
        broadcastPlayed = handedBroadcast?.played == true
        if (handedBroadcast != null && broadcastWalk == null) broadcastWalk = createBroadcastWalk()
        val streamMediaKind = intent.getStringExtra(EXTRA_STREAM_MEDIA_KIND)
        currentStreamMediaKind = streamMediaKind
        val streamChannelUrl = intent.getStringExtra(EXTRA_STREAM_CHANNEL_URL)?.takeIf { it.isNotBlank() }
        currentStreamChannelUrl = streamChannelUrl
        // Only a direct stream carries a kind; a local file and a downloaded copy need no channel at
        // all, and prepare() on a null kind would claim one for a file already on disk.
        streamMediaKind?.let(streamPlaybackSession::prepare)
        val positionMs = handed?.positionMs ?: intent.getLongExtra(EXTRA_POSITION_MS, 0L)
        carryUri = uri
        elapsedCarry = handed?.elapsedCarry ?: intent.takeIf { it.hasExtra(EXTRA_ELAPSED_CARRY_MS) }
            ?.let { WearElapsedCarry(it.getLongExtra(EXTRA_ELAPSED_CARRY_MS, 0L)) }
        backgroundSessionState.start(
            WearBackgroundSession(
                fileId = intent.getLongExtra(EXTRA_FILE_ID, NO_FILE_ID),
                mediaUri = uri,
                streamMediaKind = streamMediaKind,
                positionMs = positionMs,
                isPlaying = true,
                broadcastRoute = broadcastRoute,
                networkSourceId = networkSourceId,
                streamChannelUrl = streamChannelUrl,
                elapsedCarry = elapsedCarry
            )
        )
        registerHandoff()
        if (handed != null) {
            continueHandedPlayer(handed)
        } else {
            playNewServiceItem(uri, handedTitle, file, copy, positionMs)
        }
    }

    private fun playNewServiceItem(
        uri: String,
        handedTitle: String?,
        file: WearMediaFile?,
        copy: NetworkAudioCopy?,
        positionMs: Long
    ) {
        val exoPlayer = player ?: buildPlayer().also {
            player = it
            progressTicker = createProgressTicker(it)
        }
        if (mediaSession == null) {
            attachMediaSession(exoPlayer)
        }
        val title = handedTitle
            ?: file?.title?.takeIf { it.isNotBlank() }
            ?: file?.name
            ?: getString(R.string.wear_background_playback)
        val artist = file?.artist?.takeIf { it.isNotBlank() }
        val metadataBuilder = MediaMetadata.Builder()
            .setTitle(title)
            .setArtist(artist)
        file?.albumArt?.let { metadataBuilder.setArtworkUri(it) }
        val mediaItem = MediaItem.Builder()
            .setUri(uri)
            .setTag(copy?.content)
            .setMediaMetadata(metadataBuilder.build())
            .build()
        exoPlayer.setMediaItem(mediaItem)
        exoPlayer.prepare()
        // A live item is left at its own edge: zero would send a windowed live source back to the window's start.
        if (elapsedCarry == null) exoPlayer.seekTo(positionMs)
        exoPlayer.playWhenReady = true
    }

    /**
     * FMSAND-6161: the screen's player goes on playing and this service becomes its owner. The listener joins a
     * player that is already running, so the states it missed are told to it once by hand - which also ends the
     * session when the sound died between the two owners.
     */
    private fun continueHandedPlayer(handed: WearHandedPlayer) {
        val running = handed.player
        val spare = player
        progressTicker?.stop()
        detachPlayerListener(spare)
        player = running
        progressTicker = createProgressTicker(running)
        attachPlayerListener(running)
        attachMediaSession(running)
        spare?.release()
        playerListener.onPlaybackStateChanged(running.playbackState)
        if (!isStopping) {
            playerListener.onIsPlayingChanged(running.isPlaying)
        }
    }

    private fun attachPlayerListener(target: ExoPlayer) {
        target.addListener(playerListener)
    }

    private fun detachPlayerListener(target: ExoPlayer?) {
        target?.removeListener(playerListener)
    }

    /**
     * FMSAND-6161: a returning screen takes the running player and this service ends without touching the sound.
     * While waiting for a background network track's first bytes there is no live item to hand back, so return null.
     */
    private fun giveBackPlayer(): WearHandedPlayer? {
        val running = player?.takeUnless {
            isStopping || trackManager?.isWaitingForNetworkTrack == true || it.currentMediaItem == null
        } ?: return null
        isStopping = true
        playerGivenBack = true
        player = null
        detachPlayerListener(running)
        progressTicker?.stop()
        stallWatchdog?.cancel()
        broadcastWalk?.cancel()
        broadcastRoute = null
        trackManager?.cancelPending()
        // The session must let go of the player now: its notification would otherwise follow the screen's sound.
        mediaSession?.let { session ->
            if (isSessionAdded(session)) {
                removeSession(session)
            }
            session.release()
        }
        mediaSession = null
        val positionMs = running.currentPosition.coerceAtLeast(0L)
        val carry = elapsedCarry
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
        return WearHandedPlayer(running, positionMs, carry)
    }

    private fun currentPositionMs(): Long = player?.currentPosition?.coerceAtLeast(0) ?: 0L

    /**
     * S4902: an idle state is a walk's own `stop()` or an error that [Player.Listener.onPlayerError] already
     * walks, so with a broadcast held it ends nothing by itself. A live source has no last second, so an end is a
     * producer that stopped or a link that broke, and only the walk and its after-end question can tell them apart.
     */
    private fun onBroadcastPlaybackState(playbackState: Int) {
        when (playbackState) {
            Player.STATE_READY -> {
                broadcastPlayed = true
                broadcastWalk?.markPlayed()
            }
            Player.STATE_ENDED -> walkBroadcast(WearStreamFailure.ENDED)
            else -> Unit
        }
    }

    private fun walkBroadcast(failure: WearStreamFailure) {
        val route = broadcastRoute?.takeIf { !isStopping } ?: return
        broadcastWalk?.walk(route, fromTop = false, failure = failure, afterPlay = broadcastPlayed)
    }

    private fun createBroadcastWalk() = BroadcastEndpointWalkManager(
        scope = serviceScope,
        walkEndpoints = walkBroadcastEndpoints,
        networkChannel = networkChannelMonitor.channel,
        reconnectRoute = { broadcastRoute?.takeIf { player?.playWhenReady == true && !isStopping } },
        onMoved = ::moveToBroadcastEndpoint,
        onExhausted = { failure ->
            Timber.i("WearPlaybackService: no endpoint of the broadcast plays (%s), ending the session", failure)
            stopPlaybackAndSelf()
        },
    )

    /** The item keeps its title and artwork; only the address moves, and the session follows it for the screen. */
    private fun moveToBroadcastEndpoint(next: WearBroadcastPlayback.Playable) {
        val exoPlayer = player
        val route = next.route
        if (exoPlayer == null || route == null || isStopping) return
        broadcastRoute = route
        val item = exoPlayer.currentMediaItem?.buildUpon()?.setUri(next.url)?.build() ?: MediaItem.fromUri(next.url)
        exoPlayer.stop()
        exoPlayer.setMediaItem(item)
        exoPlayer.prepare()
        exoPlayer.playWhenReady = true
        backgroundSessionState.moveBroadcast(next.url, route)
    }

    /**
     * S2848: read straight off the player rather than from the callback's argument - a stall is a
     * combination of three of its properties, and a listener carries only one of them at a time.
     */
    private fun updateStallWatch() {
        val exoPlayer = player ?: return
        val activity = if (trackManager?.isWaitingForNetworkTrack == true) {
            BackgroundPlaybackActivity.Stalled
        } else {
            val playbackState = exoPlayer.playbackState
            WearPlaybackStallPolicy.activityOf(
                playWhenReady = exoPlayer.playWhenReady,
                isPlaying = exoPlayer.isPlaying,
                isEndedOrIdle = playbackState == Player.STATE_ENDED || playbackState == Player.STATE_IDLE
            )
        }
        stallWatchdog?.onActivityChanged(activity)
    }

    /**
     * Strategic §5.2: while the app is minimized this service is the only thing that knows what is
     * playing, so the complication and the phone have to read it from here or read a screen's last
     * word - which is a session that already ended.
     *
     * The set's own current file is what names the track: the service holds one media item and no
     * metadata of its own, and the set is the same one the screen paged through.
     */
    private fun publishPlaybackState(isPlaying: Boolean) {
        val file = playbackSetManager.currentSet.value?.current
        val name = file?.name ?: return
        val payload = wearPlaybackStatePayload(
            selected = null,
            isPlaying = isPlaying,
            fileName = name,
            positionMs = elapsedCarry?.elapsedAt(currentPositionMs()) ?: currentPositionMs(),
            durationMs = player?.duration?.coerceAtLeast(0) ?: 0L,
            mediaType = "AUDIO"
        )
        val streamUrl = currentStreamChannelUrl
        val fileTarget = resolveNowPlayingFileTarget(
            mediaFile = file,
            selected = null,
            defaultMimeType = NOW_PLAYING_AUDIO_MIME,
            networkSourceIdOverride = trackManager?.networkSourceId,
            isDirectStream = currentStreamMediaKind != null || currentStreamChannelUrl != null
        )
        serviceScope.launch {
            publishPlaybackStateUseCase(payload)
            nowPlayingRepository.setNowPlaying(
                file.title?.takeIf { it.isNotBlank() } ?: name,
                file.artist,
                streamUrl,
                fileTarget
            )
            nowPlayingRepository.setPlaying(isPlaying)
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

    /**
     * The watch app was swiped away. Playback the owner cannot see and did not leave running is not
     * what this ticket is for - exiting stops, minimizing does not (strategic §3.3).
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        stopPlaybackAndSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        playerHandoff.unregister(giveBack)
        progressTicker?.stop()
        progressTicker = null
        stallWatchdog?.cancel()
        stallWatchdog = null
        broadcastWalk?.cancel()
        broadcastWalk = null
        broadcastRoute = null
        backgroundSessionState.clear()
        streamPlaybackSession.clear()
        // The scope outlives this callback by exactly one write. Cancelling it here instead would
        // drop the flag clear on the one path that does not go through stopPlaybackAndSelf - the
        // explicit exit, which calls stopService and arrives straight at onDestroy - and the
        // complication would keep saying the watch is playing after the app is gone.
        // A player given back to the screen is still playing, and the screen already owns the flag.
        serviceScope.launch { if (!playerGivenBack) nowPlayingRepository.clearPlayingFlag() }
            .invokeOnCompletion { serviceScope.cancel() }
        mediaSession?.release()
        mediaSession = null
        detachPlayerListener(player)
        player?.release()
        player = null
        trackManager?.release()
        trackManager = null
        currentStreamMediaKind = null
        currentStreamChannelUrl = null
        super.onDestroy()
    }

    private fun buildPlayer(): ExoPlayer {
        // Matches WearAppModule.provideExoPlayer: the same content type and usage, and audio focus
        // handled by the player, so background playback ducks and pauses like the screen-owned one.
        val audioAttributes = AudioAttributes.Builder()
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .setUsage(C.USAGE_MEDIA)
            .build()
        val handleAudioFocus = true
        val renderersFactory = DefaultRenderersFactory(this)
            .setEnableDecoderFallback(true)
        val mediaSourceFactory = com.sza.fastmediasorter.wear.data.network.WearStreamDataSourceFactoryProvider
            .createMediaSourceFactory(this)
        return ExoPlayer.Builder(this, renderersFactory)
            .setMediaSourceFactory(mediaSourceFactory)
            .setAudioAttributes(audioAttributes, handleAudioFocus)
            .setHandleAudioBecomingNoisy(true)
            .setStuckBufferingDetectionTimeoutMs(WEAR_PLAYER_STUCK_BUFFERING_TIMEOUT_MS)
            .build()
            .also(::attachPlayerListener)
    }

    private fun startInForeground() {
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.wear_background_playback))
            .setSmallIcon(NotificationIcons.STATUS_BAR)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .setOngoing(true)
            .setSilent(true)
            .build()
        ServiceCompat.startForeground(
            this,
            WearNotificationIds.BACKGROUND_PLAYBACK,
            notification,
            foregroundServiceType()
        )
    }

    /**
     * Clearing the flag is the last thing this session owes the complication and the phone, and it
     * runs here rather than in [onDestroy] because that is where the scope carrying it is cancelled -
     * a write launched one line before the cancel is a write that never happens. Every path that ends
     * a session passes through here: the end of the set, an error, the stop command and task removal.
     */
    private fun stopPlaybackAndSelf() {
        if (isStopping) {
            return
        }
        isStopping = true
        trackManager?.cancelPending()
        serviceScope.launch { nowPlayingRepository.clearPlayingFlag() }
        player?.stop()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun foregroundServiceType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        } else {
            FOREGROUND_SERVICE_TYPE_NONE
        }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return
        }
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.wear_background_playback_channel_name),
                NotificationManager.IMPORTANCE_LOW
            )
        )
    }

    companion object {
        const val ACTION_START = "com.sza.fastmediasorter.wear.action.START_BACKGROUND_PLAYBACK"
        const val ACTION_STOP = "com.sza.fastmediasorter.wear.action.STOP_BACKGROUND_PLAYBACK"

        private const val CHANNEL_ID = "wear_background_playback"
        private const val EXTRA_MEDIA_URI = "com.sza.fastmediasorter.wear.extra.MEDIA_URI"
        private const val EXTRA_POSITION_MS = "com.sza.fastmediasorter.wear.extra.POSITION_MS"
        private const val EXTRA_STREAM_MEDIA_KIND = "com.sza.fastmediasorter.wear.extra.STREAM_MEDIA_KIND"
        private const val EXTRA_FILE_ID = "com.sza.fastmediasorter.wear.extra.FILE_ID"
        private const val EXTRA_TITLE = "com.sza.fastmediasorter.wear.extra.TITLE"
        private const val EXTRA_NETWORK_SOURCE_ID = "com.sza.fastmediasorter.wear.extra.NETWORK_SOURCE_ID"
        const val EXTRA_PLAYER_OFFERED = "com.sza.fastmediasorter.wear.extra.PLAYER_OFFERED"
        const val EXTRA_STREAM_CHANNEL_URL = "com.sza.fastmediasorter.wear.extra.STREAM_CHANNEL_URL"
        const val EXTRA_ELAPSED_CARRY_MS = "com.sza.fastmediasorter.wear.extra.ELAPSED_CARRY_MS"

        /** The id the audio screen uses for "no file", so a session with none matches no screen. */
        const val NO_FILE_ID = -1L

        fun startIntent(
            context: Context,
            fileId: Long,
            mediaUri: String,
            positionMs: Long,
            streamMediaKind: String?,
            title: String? = null,
            networkSourceId: String? = null
        ): Intent =
            Intent(context, WearPlaybackService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_FILE_ID, fileId)
                .putExtra(EXTRA_MEDIA_URI, mediaUri)
                .putExtra(EXTRA_POSITION_MS, positionMs)
                .putExtra(EXTRA_STREAM_MEDIA_KIND, streamMediaKind)
                .putExtra(EXTRA_TITLE, title)
                .putExtra(EXTRA_NETWORK_SOURCE_ID, networkSourceId)

        fun stopIntent(context: Context): Intent =
            Intent(context, WearPlaybackService::class.java).setAction(ACTION_STOP)
    }
}
