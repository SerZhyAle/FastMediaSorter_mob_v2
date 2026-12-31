package com.sza.fastmediasorter.ui.player.helpers

import android.content.Context
import android.net.Uri
import android.os.Looper
import androidx.annotation.StringRes
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.cache.UnifiedFileCache
import com.sza.fastmediasorter.core.capability.MediaCapabilities
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.core.util.errorUnlessCancellation
import com.sza.fastmediasorter.domain.model.MediaExtensions
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.SortMode
import com.sza.fastmediasorter.domain.repository.ResourceRepository
import com.sza.fastmediasorter.domain.usecase.DownloadCloudFileToCacheUseCase
import com.sza.fastmediasorter.domain.usecase.DownloadNetworkFileUseCase
import com.sza.fastmediasorter.domain.usecase.GetMediaFilesUseCase
import com.sza.fastmediasorter.ui.player.PlayerViewModel
import dagger.Lazy
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What a host of a slideshow wants to hear beside the current slide.
 *
 * @property resourceId the music source, null when the show has no music.
 */
data class SlideshowMusicRequest(
    val slideshowActive: Boolean,
    val resourceId: Long?,
    val paused: Boolean,
    val slideType: MediaType?,
)

/**
 * Slideshow background music (MEDIA-VIEWER section 1 rule 7): the Android side of
 * [SlideshowMusicSession], which decides what plays and when.
 */
@Singleton
class BackgroundMusicManager @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val resourceRepository: ResourceRepository,
    private val getMediaFilesUseCase: GetMediaFilesUseCase,
    private val downloadNetworkFileUseCase: DownloadNetworkFileUseCase,
    private val downloadCloudFileToCacheUseCase: Lazy<DownloadCloudFileToCacheUseCase>,
    private val fileCache: UnifiedFileCache,
    private val mediaCapabilities: MediaCapabilities,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {
    private var musicPlayer: ExoPlayer? = null

    // S0908: kept so every musicPlayer teardown path can remove this exact instance first.
    private var musicPlayerListener: Player.Listener? = null

    // S0896: this manager is @Singleton (one instance backs every PlayerActivity window), so in
    // split-screen/freeform multi-window two windows can share it. Reference-counted so the
    // first-destroyed window's release() does not tear down the shared player/listeners out from
    // under a surviving window still using them - only the last release() actually tears down.
    private var activeHostCount = 0

    // Track name callback for UI display
    private var onTrackChangedListener: ((trackName: String?) -> Unit)? = null

    // Error callback for music loading failures
    private var onMusicErrorListener: ((errorMessage: String) -> Unit)? = null

    /** The name last handed to the track listener, for a host that rebuilt its label. */
    var currentTrackName: String? = null
        private set

    /**
     * Flag to prevent background music during audio slideshow photo mode.
     * Set by PlayerActivity when entering/exiting audio slideshow photo mode.
     */
    var isAudioSlideshowPhotoMode: Boolean = false

    // ExoPlayer and the session state are confined to Main; scans and downloads hop to IO.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val session = SlideshowMusicSession(PlayerBackend(), scope)
    private var healthCheckJob: Job? = null

    /**
     * Set listener for track name changes (for UI display during slideshow)
     */
    fun setOnTrackChangedListener(listener: ((trackName: String?) -> Unit)?) {
        this.onTrackChangedListener = listener
    }

    /**
     * Set listener for music loading errors (for toast notifications)
     */
    fun setOnMusicErrorListener(listener: ((errorMessage: String) -> Unit)?) {
        this.onMusicErrorListener = listener
    }

    /**
     * Acquire this singleton for one host (PlayerActivity, the immersive session). Every call must be
     * paired with exactly one [release] - internal rebuilds go through [ensurePlayer] instead, which
     * does not count.
     */
    fun initialize() {
        // ExoPlayer MUST be created on Main thread
        onMain {
            // S0896: counts acquire calls regardless of whether the player already existed, so a
            // matching release() always sees the correct number of active hosts.
            activeHostCount++
            ensurePlayer()
        }
    }

    fun updateState(state: PlayerViewModel.PlayerState) {
        update(
            SlideshowMusicRequest(
                slideshowActive = state.isSlideShowActive,
                resourceId = state.slideshowMusicResourceId.takeIf { state.enableSlideshowBackgroundMusic },
                paused = state.isPaused,
                slideType = state.currentFile?.type,
            ),
        )
    }

    /** The same for any host of a slideshow; the immersive session is the second one. */
    fun update(request: SlideshowMusicRequest) {
        onMain {
            // The host guard keeps a late state emission (after the last host released) from building
            // an unowned player (S1293).
            val wantedSource = SlideshowMusicRules.wantedSource(
                slideshowActive = request.slideshowActive,
                musicEnabled = request.resourceId != null,
                resourceId = request.resourceId,
                audioSupported = mediaCapabilities.supportsAudio,
                photosBehindAudio = isAudioSlideshowPhotoMode,
            ).takeIf { activeHostCount > 0 }
            if (wantedSource != null) ensurePlayer()
            session.update(wantedSource, SlideshowMusicRules.maySound(request.paused, request.slideType))
        }
    }

    /** True when the user explicitly paused background music from the track pill. */
    val isMusicPausedByUser: Boolean get() = session.isUserPaused

    /** Toggle user pause for background music without stopping or pausing the slideshow. */
    fun toggleMusicPause() {
        onMain { session.toggleUserPause() }
    }

    /** Skip to another track of the same source; called from the track pill menu. */
    fun skipToNextRandomTrack() {
        onMain { session.skip() }
    }

    fun release() {
        onMain {
            activeHostCount = (activeHostCount - 1).coerceAtLeast(0)
            // S0896: another window still owns this singleton - do not tear down its player/listeners.
            if (activeHostCount == 0) tearDown()
        }
    }

    private fun tearDown() {
        // Drop listener lambdas first: they capture the host PlayerActivity (S0726/S0715 P2).
        onTrackChangedListener = null
        onMusicErrorListener = null
        session.end()
        currentTrackName = null
        // The viewer can close while in photos-behind-audio mode, which would mute every later show.
        isAudioSlideshowPhotoMode = false
        healthCheckJob?.cancel()
        releaseMusicPlayerInstance()
        Timber.d("BackgroundMusic: Released all resources")
    }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            scope.launch { block() }
        }
    }

    /**
     * Build the player if it is missing, without claiming a host slot.
     *
     * S1293: lazy-playback paths used to call [initialize], inflating activeHostCount with no
     * matching release. One such rebuild wedged the count above zero forever, so release()
     * early-returned for every later host: the ExoPlayer was never released, the health check kept
     * running, and the listener lambdas kept the destroyed PlayerActivity reachable for the rest of
     * the process lifetime.
     */
    private fun ensurePlayer() {
        if (musicPlayer != null) return
        val audioAttributes = AudioAttributes.Builder()
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .setUsage(C.USAGE_MEDIA)
            .build()
        val player = ExoPlayer.Builder(context)
            .setAudioAttributes(audioAttributes, true)
            .build()
        player.volume = MUSIC_VOLUME
        val listener = createMusicPlaybackListener()
        musicPlayerListener = listener
        player.addListener(listener)
        musicPlayer = player
        startHealthCheck()
        Timber.d("BackgroundMusic: Player initialized")
    }

    // S0908: extracted (rather than an inline object expression passed straight into player
    // registration) so the reference can be stored in musicPlayerListener and torn down
    // symmetrically - matches the createPlayerErrorListener() pattern used elsewhere in the player stack.
    private fun createMusicPlaybackListener(): Player.Listener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_ENDED) session.onTrackEnded()
        }

        override fun onPlayerError(error: PlaybackException) {
            val isIoError = error.errorCode in IO_ERROR_CODES ||
                generateSequence<Throwable>(error) { it.cause }.any { it is IOException }
            if (isIoError) {
                Timber.w("BackgroundMusic: IO error on a track, skipping it (file moved or unavailable)")
            } else {
                Timber.e(error, "BackgroundMusic: track failed to play: ${error.errorCodeName}")
            }
            session.onTrackFailed()
        }
    }

    private fun play(player: ExoPlayer) {
        if (player.playbackState == Player.STATE_IDLE && player.mediaItemCount > 0) player.prepare()
        player.play()
    }

    /** Watchdog: resumes a player that stopped while its track is meant to be audible. */
    private fun startHealthCheck() {
        healthCheckJob?.cancel()
        healthCheckJob = scope.launch {
            while (isActive) {
                delay(HEALTH_CHECK_INTERVAL_MS)
                resumeStalledPlayback()
            }
        }
    }

    private fun resumeStalledPlayback() {
        val player = musicPlayer ?: return
        val stalled = !player.isPlaying && player.playbackState != Player.STATE_BUFFERING
        if (session.isSounding && stalled) {
            Timber.w("BackgroundMusic: player stalled in state ${player.playbackState}, resuming")
            play(player)
        }
    }

    // Scanners surface IO, authentication and protocol failures of every transport; all mean "unavailable".
    @Suppress("TooGenericExceptionCaught")
    private suspend fun scanSource(resourceId: Long): List<MediaFile>? = withContext(ioDispatcher) {
        try {
            val resource = resourceRepository.getResourceById(resourceId)
            if (resource == null) {
                Timber.w("BackgroundMusic: Resource not found: $resourceId")
                null
            } else if (resource.isPinProtected) {
                // SOURCE-PIN rule 2: music plays with no dialog moment, and a PIN mid-show would stop it.
                Timber.w("BackgroundMusic: music source $resourceId is PIN-protected - treated as unavailable")
                null
            } else {
                getMediaFilesUseCase(resource = resource, sortMode = SortMode.NAME_ASC, showHiddenFiles = false)
                    .first()
                    .filter {
                        it.type == MediaType.AUDIO &&
                            !MediaExtensions.isUnsupportedAudioPath(it.path) &&
                            !MediaExtensions.isUnsupportedAudioPath(it.name)
                    }
            }
        } catch (e: Exception) {
            e.errorUnlessCancellation("BackgroundMusic: Failed to scan music resource $resourceId")
            null
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun prepareMediaItem(file: MediaFile): MediaItem? = withContext(ioDispatcher) {
        try {
            playableUri(file)?.let { MediaItem.fromUri(it) }
        } catch (e: Exception) {
            e.errorUnlessCancellation("BackgroundMusic: Failed to prepare ${file.name}")
            null
        }
    }

    private suspend fun playableUri(file: MediaFile): Uri? = when {
        NETWORK_SCHEMES.any { file.path.startsWith(it, ignoreCase = true) } -> cachedNetworkCopy(file)
        file.path.startsWith(CLOUD_SCHEME, ignoreCase = true) -> cachedCloudCopy(file)
        // A raw path parsed as a URI is cut at '#' or '?', turning a good track into a failed one.
        file.path.startsWith("/") -> Uri.fromFile(File(file.path))
        else -> Uri.parse(file.path)
    }

    private suspend fun cachedCloudCopy(file: MediaFile): Uri? {
        val cached = downloadCloudFileToCacheUseCase.get().execute(
            cloudPath = file.path,
            fileSize = file.size,
            displayName = file.name,
        )
        if (cached == null) Timber.w("BackgroundMusic: Failed to download cloud track ${file.name}")
        return cached?.let { Uri.fromFile(it) }
    }

    private suspend fun cachedNetworkCopy(file: MediaFile): Uri? {
        if (file.size > 0L) {
            fileCache.getCachedFile(file.path, file.size)?.let { return Uri.fromFile(it) }
        }
        val stagingFile = fileCache.createStagingFile(file.path, file.size)
        var committed = false
        return try {
            val ready = downloadNetworkFileUseCase.execute(remotePath = file.path, targetFile = stagingFile)
            if (!ready) {
                Timber.w("BackgroundMusic: Failed to download ${file.name}")
                null
            } else {
                val finalFile = fileCache.commitStagingFile(file.path, file.size, stagingFile)
                committed = true
                Uri.fromFile(finalFile)
            }
        } finally {
            if (!committed) {
                stagingFile.delete()
            }
        }
    }

    // S0908: single consolidated teardown so every release path detaches the tracked listener before
    // releasing the player.
    private fun releaseMusicPlayerInstance() {
        musicPlayer?.let { player ->
            musicPlayerListener?.let(player::removeListener)
            player.release()
        }
        musicPlayer = null
        musicPlayerListener = null
    }

    @StringRes
    private fun messageFor(failure: SlideshowMusicFailure): Int = when (failure) {
        SlideshowMusicFailure.SOURCE_UNAVAILABLE -> R.string.music_resource_unavailable
        SlideshowMusicFailure.NO_AUDIO -> R.string.no_music_files
        SlideshowMusicFailure.ALL_TRACKS_FAILED -> R.string.music_all_tracks_failed
    }

    private inner class PlayerBackend : SlideshowMusicBackend<MediaItem> {
        override suspend fun scan(resourceId: Long): List<MediaFile>? = scanSource(resourceId)

        override suspend fun prepare(track: MediaFile): MediaItem? = prepareMediaItem(track)

        override fun load(prepared: MediaItem, loop: Boolean) {
            val player = musicPlayer ?: return
            player.setMediaItem(prepared)
            player.repeatMode = if (loop) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
            player.prepare()
        }

        override fun setSounding(sounding: Boolean) {
            val player = musicPlayer ?: return
            if (sounding) play(player) else player.pause()
        }

        override fun unload() {
            val player = musicPlayer ?: return
            // stop() first: clearing the playlist of a prepared player reports STATE_ENDED, which the
            // listener reads as a finished track.
            player.stop()
            player.clearMediaItems()
        }

        override fun showTrack(name: String?) {
            currentTrackName = name
            onTrackChangedListener?.invoke(name)
        }

        override fun report(failure: SlideshowMusicFailure) {
            onMusicErrorListener?.invoke(context.getString(messageFor(failure)))
        }
    }

    private companion object {
        const val MUSIC_VOLUME = 0.5f
        const val HEALTH_CHECK_INTERVAL_MS = 60_000L
        val IO_ERROR_CODES = 2000..2999
        val NETWORK_SCHEMES = listOf("smb:", "sftp:", "ftp:")
        const val CLOUD_SCHEME = "cloud:"
    }
}
