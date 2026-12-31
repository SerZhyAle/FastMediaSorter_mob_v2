package com.sza.fastmediasorter.ui.xr.helpers

import android.os.Handler
import com.sza.fastmediasorter.core.xr.VrMediaType
import com.sza.fastmediasorter.core.xr.VrSlideshowSettings
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.ui.player.helpers.BackgroundMusicManager
import com.sza.fastmediasorter.ui.player.helpers.SlideshowMusicRequest
import dagger.Lazy
import timber.log.Timber

/**
 * The slideshow of an immersive session: when the current item leaves by itself and what music plays
 * beside it. The music is the flat player's own, held here as a second host, so a track that was
 * running when the viewer put the headset on goes on. Main thread only.
 */
class VrSlideshowManager(
    private val music: Lazy<BackgroundMusicManager>,
    private val handler: Handler,
    private val onTimer: () -> Unit,
) {
    private var settings = VrSlideshowSettings()
    private var shownType: VrMediaType? = null

    // The last item stays the one the music plays beside while the next one is loading.
    private var musicSlide: MediaType? = null
    private var isPausedByViewer = false
    private var isHeld = false
    private var isVideoPaused = false
    private var ownsMusic = false
    private val timer = Runnable { onTimer() }

    /** There is a show, running or paused. */
    var isActive = false
        private set

    val isRunning: Boolean get() = isActive && !isPausedByViewer

    /** Null until something in the headset started, paused or ended the show. */
    var runningChange: Boolean? = null
        private set

    val skipsVideos: Boolean get() = isActive && settings.skipVideos

    fun open(newSettings: VrSlideshowSettings) {
        settings = newSettings
        isActive = newSettings.running
        isPausedByViewer = false
        sync()
    }

    /** A viewer's pause keeps the music run and only mutes it, so the same track goes on afterwards. */
    fun toggle() {
        // Nothing would ever move such a show: its files never change on a timer.
        if (settings.intervalMs == null) return
        isPausedByViewer = isRunning
        isActive = true
        runningChange = isRunning
        sync()
    }

    /** The item is about to be replaced; its timer must not fire into the loading of the next one. */
    fun onItemLeaving() {
        shownType = null
        isVideoPaused = false
        restartTimer()
    }

    /** The item is on the quad: its interval counts from here and not from the start of its loading. */
    fun onItemShown(type: VrMediaType) {
        shownType = type
        musicSlide = type.toMediaType()
        sync()
    }

    /** A file that cannot be shown keeps its place for one interval, the way a photo does. */
    fun onItemFailed() = onItemShown(VrMediaType.IMAGE)

    /** The host itself is not on screen or has lost the headset's focus. */
    fun hold(isOn: Boolean) {
        if (isHeld == isOn) return
        isHeld = isOn
        sync()
    }

    fun holdForPausedVideo(isOn: Boolean) {
        if (isVideoPaused == isOn) return
        isVideoPaused = isOn
        restartTimer()
    }

    fun restartTimer() {
        handler.removeCallbacks(timer)
        val interval = shownType?.let(settings::timerFor)
        val isCounting = isRunning && !isHeld && !(isVideoPaused && shownType == VrMediaType.VIDEO)
        if (interval != null && isCounting) handler.postDelayed(timer, interval)
    }

    /** The show is over: the end of the list, or the viewer went back to the folder. */
    fun finish() {
        if (!isActive) return
        isActive = false
        isPausedByViewer = false
        runningChange = false
        sync()
    }

    fun release() {
        handler.removeCallbacks(timer)
        if (!ownsMusic) return
        ownsMusic = false
        music.get().release()
    }

    private fun sync() {
        restartTimer()
        val hasMusic = isActive && settings.musicResourceId != null
        if (hasMusic && !ownsMusic) claimMusic()
        // Until the first item is up, the music stays the way the flat player left it.
        if (!ownsMusic || musicSlide == null) return
        music.get().update(
            SlideshowMusicRequest(
                slideshowActive = isActive,
                resourceId = settings.musicResourceId,
                paused = isPausedByViewer || isHeld,
                slideType = musicSlide,
            ),
        )
    }

    private fun claimMusic() {
        ownsMusic = true
        Timber.d("FMSAND-5934: VR slideshow takes the music of resource %s", settings.musicResourceId)
        val manager = music.get()
        manager.initialize()
        // Set by the flat player and holding its activity, which is closing right now.
        manager.setOnTrackChangedListener(null)
        manager.setOnMusicErrorListener(null)
    }

    private fun VrMediaType.toMediaType(): MediaType = when (this) {
        VrMediaType.IMAGE -> MediaType.IMAGE
        VrMediaType.VIDEO -> MediaType.VIDEO
        VrMediaType.GIF -> MediaType.GIF
    }
}
