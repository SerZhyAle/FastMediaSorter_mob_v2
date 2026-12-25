package com.sza.fastmediasorter.ui.player.helpers

import com.sza.fastmediasorter.domain.model.MediaFile
import com.sza.fastmediasorter.domain.model.MediaType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlin.random.Random

/** Why a background music run went silent for good. */
enum class SlideshowMusicFailure { SOURCE_UNAVAILABLE, NO_AUDIO, ALL_TRACKS_FAILED }

/** Everything the run session needs from the platform; [P] is a track made ready for the player. */
interface SlideshowMusicBackend<P : Any> {
    /** Audio files of the source, or null when the source cannot be read. */
    suspend fun scan(resourceId: Long): List<MediaFile>?

    /** A playable form of [track], or null when it cannot be fetched. */
    suspend fun prepare(track: MediaFile): P?

    fun load(prepared: P, loop: Boolean)

    fun setSounding(sounding: Boolean)

    /** Stop playback and release the loaded media. */
    fun unload()

    fun showTrack(name: String?)

    fun report(failure: SlideshowMusicFailure)
}

/** Eligibility rules of slideshow background music (MEDIA-VIEWER rules 7.1 and 7.4). */
object SlideshowMusicRules {
    /** The resource a running slideshow wants music from, or null when no music run should exist. */
    fun wantedSource(
        slideshowActive: Boolean,
        musicEnabled: Boolean,
        resourceId: Long?,
        audioSupported: Boolean,
        photosBehindAudio: Boolean,
    ): Long? = resourceId.takeIf { slideshowActive && musicEnabled && audioSupported && !photosBehindAudio }

    /** Music sounds only beside a slide without its own sound, while the slideshow is not paused. */
    fun maySound(paused: Boolean, slideType: MediaType?): Boolean =
        !paused && slideType != MediaType.VIDEO && slideType != MediaType.AUDIO
}

/**
 * One background music run per eligible slideshow, and the only owner of what sounds, so a late load,
 * a finished track or a player error cannot outvote the slideshow state.
 *
 * Confined to the dispatcher of [scope]; every public call must come from it.
 */
class SlideshowMusicSession<P : Any>(
    private val backend: SlideshowMusicBackend<P>,
    private val scope: CoroutineScope,
    private val random: Random = Random.Default,
) {
    private class Run(val resourceId: Long) {
        var rotation: SlideshowMusicRotation<MediaFile>? = null
        var trackName: String? = null

        // Rule 7.3 bounded recovery: an abandoned run stays silent until it ends.
        var abandoned = false
    }

    private var activeRun: Run? = null
    private var loadJob: Job? = null
    private var slideMaySound = false
    private var userPaused = false
    private var nameShown = false
    private var shownPaused = false
    private var lastShownName: String? = null

    /** True while the user explicitly paused background music via the track pill. */
    val isUserPaused: Boolean get() = userPaused

    /** True while a loaded track is meant to be audible. */
    val isSounding: Boolean get() = slideMaySound && !userPaused && activeRun?.trackName != null

    fun update(wantedResourceId: Long?, maySound: Boolean) {
        slideMaySound = maySound
        when {
            wantedResourceId == null -> end()
            activeRun?.resourceId != wantedResourceId -> start(wantedResourceId)
            else -> syncPlayback()
        }
    }

    fun end() {
        userPaused = false
        if (activeRun == null) return
        activeRun = null
        loadJob?.cancel()
        loadJob = null
        backend.unload()
        publish(null)
    }

    fun onTrackEnded() {
        val current = activeRun?.takeIf { it.trackName != null } ?: return
        current.trackName = null
        syncPlayback()
        advance(current)
    }

    fun onTrackFailed() {
        val current = activeRun?.takeIf { it.trackName != null } ?: return
        current.rotation?.markLoadedFailed()
        current.trackName = null
        syncPlayback()
        advance(current)
    }

    /** Toggle user pause for background music without stopping the slideshow. */
    fun toggleUserPause(): Boolean {
        if (activeRun == null) return false
        userPaused = !userPaused
        syncPlayback()
        return userPaused
    }

    /** Move to another track; the current one stays audible until the next is ready. */
    fun skip() {
        userPaused = false
        activeRun?.let { advance(it) }
    }

    private fun start(resourceId: Long) {
        end()
        val started = Run(resourceId)
        activeRun = started
        syncPlayback()
        loadJob = scope.launch {
            val files = backend.scan(resourceId)
            currentCoroutineContext().ensureActive()
            when {
                files == null -> abandon(started, SlideshowMusicFailure.SOURCE_UNAVAILABLE)
                files.isEmpty() -> abandon(started, SlideshowMusicFailure.NO_AUDIO)
                else -> {
                    started.rotation = SlideshowMusicRotation(files, { it.path }, random)
                    loadNext(started)
                }
            }
        }
    }

    private fun advance(run: Run) {
        if (run.rotation == null || run.abandoned) return
        loadJob?.cancel()
        loadJob = scope.launch { loadNext(run) }
    }

    // Each pass either loads a track or marks one more as failed, so the loop ends within the source size.
    private suspend fun loadNext(run: Run) {
        val rotation = run.rotation ?: return
        var loaded = false
        var track = rotation.next()
        while (!loaded && track != null) {
            val prepared = backend.prepare(track)
            // A superseded load was cancelled; its result must not reach the player.
            currentCoroutineContext().ensureActive()
            if (prepared != null) {
                present(run, rotation, track, prepared)
                loaded = true
            } else {
                rotation.markFailed(track)
                track = rotation.next()
            }
        }
        if (!loaded) abandon(run, SlideshowMusicFailure.ALL_TRACKS_FAILED)
    }

    private fun present(run: Run, rotation: SlideshowMusicRotation<MediaFile>, track: MediaFile, prepared: P) {
        rotation.onLoaded(track)
        run.trackName = track.name.substringBeforeLast(".")
        backend.load(prepared, loop = rotation.size == 1)
        syncPlayback()
    }

    private fun abandon(run: Run, failure: SlideshowMusicFailure) {
        run.abandoned = true
        run.trackName = null
        backend.unload()
        publish(null)
        backend.report(failure)
    }

    private fun syncPlayback() {
        val sounding = isSounding
        backend.setSounding(sounding)
        // Keep the track pill visible while the slide allows music even when user-paused,
        // so the user can tap it again to resume or switch sources.
        publish(activeRun?.trackName?.takeIf { slideMaySound })
    }

    // A hide is sent only after a show, so idle state updates never touch the label.
    private fun publish(name: String?) {
        if (name == null && !nameShown) return
        val paused = userPaused && name != null
        val sameDisplay = name != null && name == lastShownName && paused == shownPaused
        if (nameShown && sameDisplay) return
        nameShown = name != null
        shownPaused = paused
        lastShownName = name
        backend.showTrack(name)
    }
}
