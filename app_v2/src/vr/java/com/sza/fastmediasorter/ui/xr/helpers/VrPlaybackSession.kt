package com.sza.fastmediasorter.ui.xr.helpers

import android.os.Handler
import android.os.Looper
import com.sza.fastmediasorter.core.xr.PlayerStateSnapshot
import com.sza.fastmediasorter.core.xr.VrContinuation
import com.sza.fastmediasorter.core.xr.VrMediaType
import com.sza.fastmediasorter.domain.model.PlaybackListPosition
import com.sza.fastmediasorter.domain.model.PlaybackOrderMode
import com.sza.fastmediasorter.domain.model.PlaybackOrderRules
import com.sza.fastmediasorter.domain.model.PlaybackStep
import com.sza.fastmediasorter.ui.xr.VrPlaybackSource
import com.sza.fastmediasorter.ui.xr.VrPlaylistItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.util.EnumSet

/**
 * Viewing in the headset: the list, the file on the quad, the end of a file and the slideshow. Both
 * immersive hosts run it, so a film goes on the same way whichever way it was opened, and in the order
 * the flat player would follow. Main thread only.
 */
class VrPlaybackSession(
    private val tools: VrPlaybackTools,
    private val scope: CoroutineScope,
    private val panel: VrPlaybackPanel,
    private val host: Host,
) {

    interface Host {
        val isActive: Boolean

        /** False until the native session can take a film; [startDeferred] follows once it can. */
        val isReady: Boolean

        /** The state the flat player was left in, null when there was none. */
        fun snapshot(): PlayerStateSnapshot?

        /** The path a manual format choice of [source] may be stored under, when it is not its own. */
        fun storedFormatKey(source: VrPlaybackSource): String?

        /** The current film is about to be left; its player is still alive. */
        fun rememberPosition()

        /** Another file is taking its place and must not inherit what was remembered. */
        fun forgetPosition()

        /**
         * @param stepped false when the viewer opened this very file, true when the list led to it.
         * @param playbackError what the player said, null for a file that never reached one.
         */
        fun onItemFailed(stepped: Boolean, playbackError: String?)
    }

    /** Why viewing stands still without the viewer asking for it. */
    private enum class HoldReason { FOCUS, SCREEN }

    val decoder = VrTextureDecoder(tools.context, tools.ioDispatcher)

    private val runtime get() = tools.runtime.get()
    private val handler = Handler(Looper.getMainLooper())
    private val formats = VrStereoConfigResolver(tools.stereoDetector)
    private val slideshow = VrSlideshowManager(tools.music, handler, onTimer = ::onSlideshowTimer)
    private val playback = VrDiagnosticPlaybackController(
        context = tools.context,
        runtime = tools.runtime.get(),
        // S1271 (04.3): the resume control of the panel gates the handed-over state for this session.
        snapshotProvider = { if (panel.resumesPosition) host.snapshot() else null },
        runOnUiThread = ::runOnMain,
        isHostActive = { host.isActive },
        callbacks = VrDiagnosticPlaybackController.Callbacks(
            onError = ::onFilmFailed,
            onTracksChanged = panel::onTracksChanged,
            onCues = panel::onCues,
            onPlayerChanged = panel::onPlayerChanged,
            onPlayingChanged = ::onFilmPlayingChanged,
            onEnded = ::onFilmEnded,
        ),
    )

    private var items: List<VrPlaylistItem> = emptyList()
    private var index = NO_INDEX
    private var openedIndex = NO_INDEX
    private var order = PlaybackOrderMode.LOOP_LIST
    private var shuffleCycle: List<Int> = emptyList()

    private val holds: MutableSet<HoldReason> = EnumSet.noneOf(HoldReason::class.java)
    private var wasFocused = false

    // Kept per file so a slow decode or format read of a file already left cannot land on the next one.
    private var stillJob: Job? = null
    private var formatJob: Job? = null

    val current: VrPlaylistItem? get() = items.getOrNull(index)
    val player get() = playback.player

    /** The host stopped the film, the viewer did not: it counts as playing. */
    var isFilmHeld = false
        private set

    /** See [VrSlideshowManager.runningChange]. */
    val slideshowChange: Boolean? get() = slideshow.runningChange

    // ---- opening ----

    /** Call as early as it is known: a slideshow claims its music here, before the flat player lets go. */
    fun follow(continuation: VrContinuation) {
        order = continuation.playbackOrder
        slideshow.open(continuation.slideshow)
        val item = current ?: return
        playback.setRepeats(repeatsForever(item))
        if (item.isStill) panel.setPlaying(slideshow.isRunning)
    }

    fun open(newItems: List<VrPlaylistItem>, startIndex: Int) {
        items = newItems
        index = startIndex
        openedIndex = startIndex
        shuffleCycle = emptyList()
    }

    /** Sets the format before the first native frame, which is drawn ahead of [startDeferred]. */
    fun prepareFormat() {
        current?.let { describe(it) }
    }

    /** The native session can take a film now. A picture the list was opened on is on the quad already. */
    fun startDeferred() {
        val item = current ?: return
        if (item.isStill && index == openedIndex) {
            refineFormat(item, describe(item))
            panel.setPlaying(slideshow.isRunning)
            slideshow.onItemShown(item.mediaType)
        } else {
            load()
        }
    }

    fun load() {
        val item = current ?: return
        Timber.d("VrPlaybackSession: loading %d of %d: %s", index, items.size, item.source.displayName)
        leaveItem()
        host.forgetPosition()
        refineFormat(item, describe(item))
        when {
            item.isStill -> showStill(item)
            host.isReady -> startFilm(item)
            else -> Timber.d("VrPlaybackSession: film waits for the native session")
        }
    }

    private fun describe(item: VrPlaylistItem): RenderConfig {
        val config = formats.resolve(item.source.displayName)
        panel.showItem(item.source.displayName, item.source.isLive, config)
        return config
    }

    /**
     * The filename verdict is applied at once; the manual per-file choice and the container's own boxes
     * need the database and file reads, so they correct it a beat later.
     */
    private fun refineFormat(item: VrPlaylistItem, named: RenderConfig) {
        formatJob?.cancel()
        val source = item.source
        val keys = listOfNotNull(host.storedFormatKey(source), item.sourcePath, source.storedKey).distinct()
        // A live source has no container to read before playing.
        val container = source.openUri.takeUnless { item.isStill || source.isLive }
        formatJob = scope.launch {
            val refined = tools.formatLookup.refine(keys, container, source.displayName, named)
            if (refined != null && host.isActive) {
                Timber.d("VrStereo: corrected to %s for %s", refined, source.displayName)
                panel.applyRenderConfig(refined)
            }
        }
    }

    private fun showStill(item: VrPlaylistItem) {
        panel.setPlaying(slideshow.isRunning)
        stillJob = scope.launch {
            val decoded = decoder.decode(item.source)
            if (decoded == null) {
                failItem(item, DECODE_FAILED_LABEL, playbackError = null)
            } else {
                // The copy into the native frame is as large as the picture.
                withContext(tools.ioDispatcher) { runtime.queueFrame(decoded.bytes, decoded.width, decoded.height) }
                slideshow.onItemShown(item.mediaType)
            }
        }
    }

    private fun startFilm(item: VrPlaylistItem) {
        // Muted first: the music must not sound over the opening of the film.
        slideshow.onItemShown(VrMediaType.VIDEO)
        if (playback.start(item.source, repeatsForever(item))) {
            slideshow.holdForPausedVideo(player?.playWhenReady == false)
            if (holds.isNotEmpty()) holdFilm()
        } else {
            failItem(item, START_FAILED_LABEL, playbackError = null)
        }
    }

    private fun failItem(item: VrPlaylistItem, label: String, playbackError: String?) {
        Timber.w("VrPlaybackSession: %s: %s", label, item.source.displayName)
        panel.showProblem(item.source.displayName, label)
        panel.setPlaying(false)
        slideshow.onItemFailed()
        host.onItemFailed(stepped = index != openedIndex, playbackError = playbackError)
    }

    // ---- going on ----

    /** A film that has no neighbour to leave to, or must not leave, is looped by the player itself. */
    private fun repeatsForever(item: VrPlaylistItem): Boolean {
        val isAlone = items.size == 1 && order != PlaybackOrderMode.PLAY_THROUGH
        return item.source.isLive || order == PlaybackOrderMode.REPEAT_ONE || isAlone
    }

    fun step(forward: Boolean) {
        if (items.isEmpty()) return
        val position = listPosition()
        carryOut(
            if (forward) {
                PlaybackOrderRules.next(order, position, manual = true)
            } else {
                PlaybackOrderRules.previous(order, position, manual = true)
            },
        )
    }

    private fun goOn() {
        if (items.isEmpty()) return
        val isSkipped = { candidate: Int -> slideshow.skipsVideos && !items[candidate].isStill }
        carryOut(PlaybackOrderRules.next(order, listPosition(), manual = false, isSkipped = isSkipped))
    }

    private fun listPosition() = PlaybackListPosition(index, items.size, shuffleCycle)

    private fun carryOut(step: PlaybackStep) {
        host.rememberPosition()
        Timber.d("FMSAND-5934: VR goes on from %d of %d in %s: %s", index, items.size, order, step)
        when (step) {
            is PlaybackStep.MoveTo -> moveTo(step)
            PlaybackStep.Hold, PlaybackStep.NothingEligible -> stay()
            PlaybackStep.Stop -> stopAtListEnd()
        }
    }

    private fun moveTo(step: PlaybackStep.MoveTo) {
        shuffleCycle = step.shuffleCycle
        if (step.index == index) {
            stay()
        } else {
            index = step.index
            load()
        }
    }

    private fun stay() {
        if (playback.hasEnded) panel.play()
        slideshow.restartTimer()
    }

    /** The last frame stays, and the controls come up by themselves to say that nothing follows. */
    private fun stopAtListEnd() {
        slideshow.finish()
        panel.pause()
        panel.summon()
    }

    private fun onSlideshowTimer() {
        if (host.isActive) goOn()
    }

    private fun onFilmEnded() = goOn()

    private fun onFilmFailed(name: String, message: String) {
        host.rememberPosition()
        val item = current ?: return
        Timber.w("VrPlaybackSession: %s failed: %s", name, message)
        failItem(item, message, playbackError = message)
    }

    private fun onFilmPlayingChanged(playWhenReady: Boolean) {
        panel.setPlaying(playWhenReady)
        slideshow.holdForPausedVideo(!playWhenReady)
    }

    // ---- pausing ----

    /** On a photo the button runs the slideshow, on a film it runs the film. */
    fun togglePlayPause() {
        val item = current ?: return
        if (item.isStill) {
            slideshow.toggle()
            panel.setPlaying(slideshow.isRunning)
        } else {
            toggleFilm()
        }
    }

    private fun toggleFilm() {
        isFilmHeld = false
        val film = player
        when {
            // The film failed; the viewer asks for it once more.
            film == null -> load()
            film.playWhenReady && !playback.hasEnded -> panel.pause()
            else -> panel.play()
        }
    }

    /** A native session reports itself unfocused while it starts; that stops neither film nor music. */
    fun onFocusChanged(isFocused: Boolean) {
        if (isFocused) {
            wasFocused = true
            resume(HoldReason.FOCUS)
        } else if (wasFocused) {
            hold(HoldReason.FOCUS)
        }
    }

    fun onScreenPaused() = hold(HoldReason.SCREEN)

    fun onScreenResumed() = resume(HoldReason.SCREEN)

    private fun hold(reason: HoldReason) {
        holds += reason
        slideshow.hold(true)
        holdFilm()
    }

    private fun holdFilm() {
        if (player?.playWhenReady != true) return
        isFilmHeld = true
        panel.pause()
    }

    private fun resume(reason: HoldReason) {
        val wasHeld = holds.remove(reason)
        if (!wasHeld || holds.isNotEmpty()) return
        slideshow.hold(false)
        if (isFilmHeld) {
            isFilmHeld = false
            panel.play()
        }
    }

    // ---- closing ----

    private fun leaveItem() {
        stillJob?.cancel()
        formatJob?.cancel()
        slideshow.onItemLeaving()
        isFilmHeld = false
        playback.release()
    }

    /** Lets the file go; the list and the show stay for the next native session of the same screen. */
    fun close() = leaveItem()

    /** Back to the folder: a show does not outlive the list it was showing. */
    fun leaveList() {
        leaveItem()
        slideshow.finish()
        items = emptyList()
        index = NO_INDEX
        openedIndex = NO_INDEX
    }

    fun dispose() {
        leaveItem()
        slideshow.release()
        decoder.releaseBuffer()
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else handler.post(block)
    }

    private companion object {
        const val NO_INDEX = -1

        // English like the format badges next to them: the header of the strip is a technical line.
        const val DECODE_FAILED_LABEL = "Decode Failed"
        const val START_FAILED_LABEL = "Playback Start Failed"
    }
}
