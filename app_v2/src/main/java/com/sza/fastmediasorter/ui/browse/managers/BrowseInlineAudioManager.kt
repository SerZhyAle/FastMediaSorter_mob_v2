package com.sza.fastmediasorter.ui.browse.managers

import android.content.ContentResolver
import android.content.Context
import android.media.MediaPlayer
import android.net.Uri
import com.sza.fastmediasorter.core.util.errorUnlessCancellation
import com.sza.fastmediasorter.domain.model.MediaExtensions
import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.ResumeState
import com.sza.fastmediasorter.domain.model.ScreenType
import com.sza.fastmediasorter.domain.usecase.ByteProgressCallback
import com.sza.fastmediasorter.domain.usecase.PrepareInlineAudioUseCase
import com.sza.fastmediasorter.domain.usecase.SaveResumeStateUseCase
import com.sza.fastmediasorter.ui.browse.BrowseState
import com.sza.fastmediasorter.ui.browse.InlinePlayerState
import com.sza.fastmediasorter.ui.browse.PlaybackStatus
import com.sza.fastmediasorter.ui.player.helpers.AudioFocusManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import timber.log.Timber
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Manages inline audio playback in the Browse screen.
 *
 * Responsibilities:
 * - Start / pause / resume / stop Android MediaPlayer for local, SMB, SFTP, and Exchange audio.
 * - Download remote audio to app cache on first play; prefetch the next track.
 * - Track per-file download progress in [inlinePlayerState].
 * - Report actionable failures through [onPlaybackError] without clobbering a newer track.
 * - Save / restore inline-playback resume state via [SaveResumeStateUseCase].
 *
 * Extracted from BrowseViewModel (Wave 1 decomposition - IV.1).
 */
class BrowseInlineAudioManager(
    private val context: Context,
    private val prepareInlineAudioUseCase: PrepareInlineAudioUseCase,
    private val saveResumeStateUseCase: SaveResumeStateUseCase,
    private val windowIdProvider: () -> String,
    private val scope: CoroutineScope,
    private val stateFlow: StateFlow<BrowseState>,
    /** Called when resume logic needs to navigate to a subfolder before starting playback. */
    private val onNavigateToFolder: (String) -> Unit,
    /** Called when the current playback request cannot be started or fails during playback. */
    private val onPlaybackError: (Throwable) -> Unit,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private var player: MediaPlayer? = null
    private val prefetchInProgress = ConcurrentHashMap.newKeySet<String>()

    /** Overridden in JVM unit tests to avoid constructing native [MediaPlayer] instances. */
    internal var mediaPlayerFactory: (MediaFile, String) -> MediaPlayer = ::buildInlineMediaPlayer

    // S0862: bumped by every inlineStop()/inlineStart() call, captured by inlineStart's own IO
    // coroutine at launch - the coroutine re-checks it right before publishing 'player' so a
    // superseded load (screen-leave or rapid track-switch) releases its MediaPlayer instead of
    // orphaning it. @Volatile since inlineStop() runs on Main while the coroutine reads on IO.
    @Volatile
    private var playGeneration = 0

    // S0896: plain android.media.MediaPlayer has no ExoPlayer-style handleAudioFocus, so focus is
    // requested/abandoned manually here via the shared helper (also used by StandaloneViewManager).
    // Contract matches AudioFocusManager's ADR-2 default: pause on transient loss, stop on
    // permanent loss, no auto-resume on regain.
    private val audioFocusManager = AudioFocusManager(context) { isPermanent ->
        if (isPermanent) {
            inlineStop()
        } else if (commandPlayer { it.pause() }) {
            _inlinePlayerState.value = _inlinePlayerState.value.copy(status = PlaybackStatus.PAUSED)
        }
    }

    private val _inlinePlayerState = MutableStateFlow(InlinePlayerState())
    val inlinePlayerState: StateFlow<InlinePlayerState> = _inlinePlayerState.asStateFlow()

    // ── Public API ────────────────────────────────────────────────────────────

    /**
     * Toggle playback for [file]:
     * - IDLE / different file -> start new
     * - PLAYING same file    -> pause
     * - PAUSED  same file    -> resume
     */
    fun inlinePlayToggle(file: MediaFile) {
        if (MediaExtensions.isUnsupportedAudioPath(file.path) ||
            MediaExtensions.isUnsupportedAudioPath(file.name)
        ) {
            Timber.w("InlinePlayer: unsupported audio format refused for '%s'", file.name)
            inlineStop()
            onPlaybackError(PrepareInlineAudioUseCase.InlineAudioException.UnsupportedFormat())
            return
        }
        val current = _inlinePlayerState.value
        when {
            current.playingPath == file.path && current.status == PlaybackStatus.PLAYING -> {
                if (commandPlayer { it.pause() }) {
                    _inlinePlayerState.value = current.copy(status = PlaybackStatus.PAUSED)
                    Timber.d("InlinePlayer: paused '%s'", file.name)
                    saveResumeState()
                }
            }
            current.playingPath == file.path && current.status == PlaybackStatus.PAUSED -> {
                if (commandPlayer { it.start() }) {
                    _inlinePlayerState.value = current.copy(status = PlaybackStatus.PLAYING)
                    Timber.d("InlinePlayer: resumed '%s'", file.name)
                    saveResumeState()
                }
            }
            else -> {
                inlineStop()
                inlineStart(file)
            }
        }
    }

    /** Stop playback and release MediaPlayer resources. */
    fun inlineStop() {
        playGeneration++
        player?.let {
            try {
                it.stop()
            } catch (_: IllegalStateException) {
                Timber.d("InlinePlayer: stop ignored because player was not started")
            }
            it.release()
        }
        player = null
        // S0896: harmless no-op if focus was never held - both AudioFocusManager code paths guard
        // on their own internal state before calling the real AudioManager abandon API.
        audioFocusManager.releaseFocus()
        _inlinePlayerState.value = InlinePlayerState()
        Timber.d("InlinePlayer: stopped")
    }

    /**
     * One-shot: wait for initial file list, navigate to resume folder if needed,
     * then start inline playback of the previously playing file.
     */
    fun attemptResumeInlinePlayback(
        initialFolderPath: String?,
        initialFilePath: String?,
        isPlaying: Boolean?,
    ) {
        scope.launch {
            try {
                withTimeout(RESUME_WAIT_TIMEOUT_MS) {
                    stateFlow.first { it.mediaFiles.isNotEmpty() }
                }
                delay(RESUME_INITIAL_DELAY_MS)

                if (initialFolderPath != null) {
                    Timber.d("InlinePlayer: Resume - navigating to folder")
                    onNavigateToFolder(initialFolderPath)
                    withTimeout(RESUME_WAIT_TIMEOUT_MS) {
                        stateFlow.first {
                            it.currentPath == initialFolderPath && it.mediaFiles.isNotEmpty()
                        }
                    }
                    delay(RESUME_FOLDER_DELAY_MS)
                }

                val targetPath = initialFilePath ?: return@launch
                val targetFile = stateFlow.value.mediaFiles.firstOrNull { it.path == targetPath }
                if (targetFile != null && isPlaying == true) {
                    Timber.d("InlinePlayer: Resume - starting '%s'", targetFile.name)
                    inlinePlayToggle(targetFile)
                } else if (targetFile != null) {
                    Timber.d("InlinePlayer: Resume - found file but isPlaying=false, not auto-starting")
                } else {
                    Timber.w("InlinePlayer: Resume - target file not found")
                }
            } catch (_: TimeoutCancellationException) {
                Timber.w("InlinePlayer: Resume timed out waiting for file list")
            } catch (e: Exception) {
                e.errorUnlessCancellation("InlinePlayer: Resume failed")
            }
        }
    }

    // ── Private helpers ───────────────────────────────────────────────────────

    private fun inlineStart(file: MediaFile) {
        if (MediaExtensions.isUnsupportedAudioPath(file.path) ||
            MediaExtensions.isUnsupportedAudioPath(file.name)
        ) {
            Timber.w("InlinePlayer: unsupported audio format refused for '%s'", file.name)
            inlineStop()
            onPlaybackError(PrepareInlineAudioUseCase.InlineAudioException.UnsupportedFormat())
            return
        }
        // S0862: captured on the caller's thread before launch, so a concurrent inlineStop() or a
        // second inlineStart() (rapid track switch) is visible to this coroutine's publish check.
        val myGeneration = ++playGeneration
        // S0896: requested synchronously here (not inside the IO coroutine below) so it stays
        // ordered with inlineStop()'s releaseFocus() across rapid track switches - a
        // coroutine-deferred request could race a newer inlineStart() and steal/abandon its
        // already-granted focus instead of its own (both share one AudioFocusManager instance).
        audioFocusManager.requestFocus()
        if (!audioFocusManager.hasFocus) {
            Timber.w("InlinePlayer: audio focus denied for '%s'", file.name)
            onPlaybackError(PrepareInlineAudioUseCase.InlineAudioException.PlaybackFailed())
            return
        }
        scope.launch(ioDispatcher) {
            startForGeneration(file, myGeneration)
        }
    }

    private suspend fun startForGeneration(file: MediaFile, myGeneration: Int) {
        try {
            val localPath = resolveLocalPath(file, myGeneration).getOrElse { failure ->
                Timber.e(failure, "InlinePlayer: cannot resolve playback path for '%s'", file.name)
                failIfCurrent(myGeneration, failure)
                return
            }
            if (myGeneration == playGeneration) {
                prepareAndPublishPlayer(file, localPath, myGeneration)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e, "InlinePlayer: failed to start '%s'", file.name)
            failIfCurrent(myGeneration, e)
        }
    }

    private fun prepareAndPublishPlayer(file: MediaFile, localPath: String, myGeneration: Int) {
        _inlinePlayerState.value = _inlinePlayerState.value.copy(
            playingPath = file.path,
            status = PlaybackStatus.IDLE,
            downloadingPath = null,
            downloadProgressPercent = 0,
        )

        val newPlayer = buildPlayerOrWrap(file, localPath)
        if (myGeneration != playGeneration) {
            // S0862: superseded while building/preparing - release without touching focus or state.
            Timber.d("InlinePlayer: '%s' superseded before publish, releasing", file.name)
            newPlayer.release()
        } else {
            player = newPlayer
            _inlinePlayerState.value = InlinePlayerState(
                playingPath = file.path,
                status = PlaybackStatus.PLAYING,
            )
            newPlayer.start()
            Timber.d("InlinePlayer: started '%s'", file.name)
            saveResumeState()
            prefetchNextInlineAudio(file.path)
        }
    }

    private fun buildPlayerOrWrap(file: MediaFile, localPath: String): MediaPlayer = try {
        mediaPlayerFactory(file, localPath)
    } catch (e: CancellationException) {
        throw e
    } catch (e: FileNotFoundException) {
        throw e
    } catch (e: Exception) {
        throw PrepareInlineAudioUseCase.InlineAudioException.PlaybackFailed(e)
    }

    private fun failIfCurrent(myGeneration: Int, failure: Throwable) {
        // S0896/S0909: guard focus release, UI reset, and error event by generation so a late
        // failure from a superseded load never disturbs the track that replaced it.
        if (myGeneration == playGeneration) {
            audioFocusManager.releaseFocus()
            _inlinePlayerState.value = InlinePlayerState()
            onPlaybackError(failure)
        }
    }

    private fun MediaPlayer.openInlineSource(file: MediaFile, localPath: String) {
        // A file of a system-picker folder has its content address as the path; the String overload opens
        // that without the read grant this app holds.
        if (localPath.startsWith("${ContentResolver.SCHEME_CONTENT}://")) {
            setDataSource(context, Uri.parse(localPath))
            return
        }
        try {
            setDataSource(localPath)
        } catch (e: IOException) {
            val contentUri = file.contentUri ?: throw e
            Timber.i("InlinePlayer: direct path failed, using content URI for '%s'", file.name)
            reset()
            setDataSource(context, Uri.parse(contentUri))
        }
    }

    /**
     * S0862: build, set-data-source and prepare a [MediaPlayer] for [localPath]; on any failure
     * releases the just-constructed native player before rethrowing, since it was never assigned
     * to [player] and inlineStop() can never reach it otherwise.
     */
    private fun buildInlineMediaPlayer(file: MediaFile, localPath: String): MediaPlayer {
        val newPlayer = MediaPlayer()
        try {
            newPlayer.openInlineSource(file, localPath)
            newPlayer.prepare()
            newPlayer.setOnCompletionListener { inlinePlayNext() }
            // An async decode error leaves the player in the Error state, where pause()/start()
            // throw; returning true also keeps the completion listener from advancing the queue.
            newPlayer.setOnErrorListener { erroredPlayer, what, extra ->
                Timber.w("InlinePlayer: playback error what=%d extra=%d for '%s'", what, extra, file.name)
                if (erroredPlayer === player) {
                    inlineStop()
                    onPlaybackError(PrepareInlineAudioUseCase.InlineAudioException.PlaybackFailed())
                }
                true
            }
            return newPlayer
        } catch (e: Exception) {
            newPlayer.release()
            throw e
        }
    }

    /**
     * Runs [command] on the current player; a toggle can race the error listener, so an
     * [IllegalStateException] resets playback to idle instead of crashing the UI thread.
     */
    private fun commandPlayer(command: (MediaPlayer) -> Unit): Boolean {
        val current = player ?: return true
        return try {
            command(current)
            true
        } catch (e: IllegalStateException) {
            Timber.w(e, "InlinePlayer: player rejected command, resetting to idle")
            inlineStop()
            false
        }
    }

    private fun inlinePlayNext() {
        val currentPath = _inlinePlayerState.value.playingPath ?: return
        val audioFiles = stateFlow.value.mediaFiles.filter {
            !it.isDirectory &&
                it.type == MediaType.AUDIO &&
                !MediaExtensions.isUnsupportedAudioPath(it.path) &&
                !MediaExtensions.isUnsupportedAudioPath(it.name)
        }
        if (audioFiles.isEmpty()) return
        val idx = audioFiles.indexOfFirst { it.path == currentPath }
        val next = audioFiles[(idx + 1) % audioFiles.size]
        inlineStop()
        inlineStart(next)
    }

    private fun prefetchNextInlineAudio(currentPath: String) {
        scope.launch(ioDispatcher) {
            val audioFiles = stateFlow.value.mediaFiles.filter {
                !it.isDirectory &&
                    it.type == MediaType.AUDIO &&
                    !MediaExtensions.isUnsupportedAudioPath(it.path) &&
                    !MediaExtensions.isUnsupportedAudioPath(it.name)
            }
            if (audioFiles.size < MIN_FILES_FOR_PREFETCH) return@launch
            val index = audioFiles.indexOfFirst { it.path == currentPath }
            if (index < 0) return@launch
            val next = audioFiles[(index + 1) % audioFiles.size]
            if (!prepareInlineAudioUseCase.isRemoteCacheable(next.path)) return@launch
            val added = prefetchInProgress.add(next.path)
            if (!added) return@launch
            try {
                val cacheFile = getInlineAudioCacheFile(next)
                if (cacheFile.exists() && cacheFile.length() > 0L) return@launch
                Timber.d("InlinePlayer: prefetching '%s'", next.name)
                downloadRemoteAudioToCache(next, showProgress = false, expectedGeneration = null)
            } finally {
                prefetchInProgress.remove(next.path)
            }
        }
    }

    private suspend fun resolveLocalPath(file: MediaFile, expectedGeneration: Int): Result<String> {
        val path = file.path
        return if (prepareInlineAudioUseCase.isRemoteCacheable(path)) {
            val cacheFile = getInlineAudioCacheFile(file)
            if (cacheFile.exists() && cacheFile.length() > 0L) {
                Timber.d("InlinePlayer: cache hit for '%s'", file.name)
                Result.success(cacheFile.absolutePath)
            } else {
                if (expectedGeneration == playGeneration) {
                    _inlinePlayerState.value = _inlinePlayerState.value.copy(
                        playingPath = file.path,
                        status = PlaybackStatus.IDLE,
                        downloadingPath = file.path,
                        downloadProgressPercent = 0,
                    )
                }
                downloadRemoteAudioToCache(file, showProgress = true, expectedGeneration = expectedGeneration)
            }
        } else if (prepareInlineAudioUseCase.isDirectPlayable(path)) {
            Result.success(path)
        } else {
            Result.failure(PrepareInlineAudioUseCase.InlineAudioException.UnsupportedScheme())
        }
    }

    private fun getInlineAudioCacheFile(file: MediaFile): File {
        val cacheDir = File(context.cacheDir, CACHE_DIR_NAME)
        cacheDir.mkdirs()
        return File(cacheDir, "${file.path.hashCode()}_${file.name}")
    }

    private suspend fun downloadRemoteAudioToCache(
        file: MediaFile,
        showProgress: Boolean,
        expectedGeneration: Int?,
    ): Result<String> {
        val resource = stateFlow.value.resource
        val cacheFile = getInlineAudioCacheFile(file)
        val progressCallback = if (showProgress) {
            createProgressCallback(file.path, expectedGeneration)
        } else {
            null
        }
        val result = prepareInlineAudioUseCase.downloadToCache(
            filePath = file.path,
            fileSize = file.size,
            credentialsId = resource?.credentialsId,
            hostKeyFingerprint = resource?.hostKeyFingerprint,
            targetFile = cacheFile,
            progressCallback = progressCallback,
        )
        return result.fold(
            onSuccess = { savedFile ->
                Timber.d("InlinePlayer: download complete, size=%d", savedFile.length())
                evictInlineAudioCacheIfNeeded(savedFile)
                if (showProgress) resetDownloadProgressIfCurrent(expectedGeneration)
                Result.success(savedFile.absolutePath)
            },
            onFailure = { failure ->
                if (showProgress) resetDownloadProgressIfCurrent(expectedGeneration)
                Result.failure(failure)
            },
        )
    }

    private fun createProgressCallback(filePath: String, expectedGeneration: Int?): ByteProgressCallback {
        var lastReportedPercent = -1
        return object : ByteProgressCallback {
            override suspend fun onProgress(bytesTransferred: Long, totalBytes: Long, speedBytesPerSecond: Long) {
                val isCurrent = expectedGeneration == null || expectedGeneration == playGeneration
                if (totalBytes <= 0L || !isCurrent) return
                val percent = ((bytesTransferred * PROGRESS_PERCENT_MAX) / totalBytes)
                    .toInt()
                    .coerceIn(0, PROGRESS_PERCENT_MAX)
                val shouldReport = percent != lastReportedPercent &&
                    percent - lastReportedPercent >= PROGRESS_REPORT_STEP
                if (shouldReport && (expectedGeneration == null || expectedGeneration == playGeneration)) {
                    lastReportedPercent = percent
                    _inlinePlayerState.value = _inlinePlayerState.value.copy(
                        playingPath = filePath,
                        downloadingPath = filePath,
                        downloadProgressPercent = percent,
                    )
                }
            }
        }
    }

    private fun resetDownloadProgressIfCurrent(expectedGeneration: Int?) {
        if (expectedGeneration == null || expectedGeneration == playGeneration) {
            _inlinePlayerState.value = _inlinePlayerState.value.copy(
                downloadingPath = null,
                downloadProgressPercent = 0,
            )
        }
    }

    private fun saveResumeState() {
        val inlineState = _inlinePlayerState.value
        val playingPath = inlineState.playingPath ?: return
        val currentState = stateFlow.value
        val resource = currentState.resource ?: return
        scope.launch {
            try {
                val resumeState = ResumeState(
                    filePath = playingPath,
                    resourceId = resource.id,
                    currentFolderPath = currentState.currentPath,
                    screenType = ScreenType.BROWSER,
                    sortMode = currentState.sortMode,
                    isPlaying = inlineState.status == PlaybackStatus.PLAYING,
                    isSlideshowEnabled = false,
                    mediaType = MediaType.AUDIO,
                    savedAt = System.currentTimeMillis(),
                )
                saveResumeStateUseCase(windowIdProvider(), resumeState)
            } catch (e: Exception) {
                e.errorUnlessCancellation("InlinePlayer: Failed to save resume state")
            }
        }
    }

    /**
     * Prune the inline-audio download cache to [INLINE_AUDIO_CACHE_CAP_BYTES], oldest first. Without
     * a bound the dir grew forever (every played/prefetched track kept in full). Never deletes [keep] (the
     * file just written); the currently-playing file's descriptor is already open in MediaPlayer, so
     * evicting its on-disk cache entry is harmless.
     */
    private fun evictInlineAudioCacheIfNeeded(keep: File) {
        val cacheDir = File(context.cacheDir, CACHE_DIR_NAME)
        val files = cacheDir.listFiles()?.filter { it.isFile }.orEmpty()
        var total = files.sumOf { it.length() }
        if (total <= INLINE_AUDIO_CACHE_CAP_BYTES) return
        for (f in files.sortedBy { it.lastModified() }) {
            if (total <= INLINE_AUDIO_CACHE_CAP_BYTES) break
            if (f.absolutePath == keep.absolutePath) continue
            val len = f.length()
            if (f.delete()) total -= len
        }
    }

    private companion object {
        const val CACHE_DIR_NAME = "inline_audio"
        const val MIN_FILES_FOR_PREFETCH = 2
        const val PROGRESS_PERCENT_MAX = 100
        const val PROGRESS_REPORT_STEP = 2
        const val RESUME_WAIT_TIMEOUT_MS = 15_000L
        const val RESUME_INITIAL_DELAY_MS = 300L
        const val RESUME_FOLDER_DELAY_MS = 200L

        // Cap the inline-audio remote download cache; oldest entries are pruned on each new download.
        const val INLINE_AUDIO_CACHE_CAP_BYTES = 256L * 1024L * 1024L
    }
}
