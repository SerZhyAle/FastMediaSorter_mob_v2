package com.sza.fastmediasorter.ui.xr.helpers

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.text.format.DateUtils
import androidx.media3.common.text.CueGroup
import androidx.media3.exoplayer.ExoPlayer
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.xr.VrLegendPreferences
import com.sza.fastmediasorter.core.xr.runtime.DiagnosticXrRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import timber.log.Timber
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * The playback controls of an immersive session: the strip, its legend and its settings, subtitles and
 * tracks. Both immersive hosts show this one panel, so a film has the same controls whichever way it
 * was opened.
 *
 * The strip, the legend, the settings and the folder grid share one HUD texture. [attach] lets the
 * panel draw there, [present] takes the quad over, and after [detach] nothing of the panel can paint
 * over the surface that follows it. Main thread only.
 */
class VrPlaybackPanel(
    private val context: Context,
    private val runtime: DiagnosticXrRuntime,
    private val scope: CoroutineScope,
    private val legendPreferences: VrLegendPreferences,
    private val settingsReader: VrHudSettingsReader,
    private val mode: Mode,
    private val host: Host,
) {

    /**
     * @property strip false for the diagnostic list, which shows the filename banner instead.
     * @property gridButton true when there is a folder grid to go back to.
     */
    data class Mode(val strip: Boolean, val gridButton: Boolean)

    interface Host {
        val isActive: Boolean
        val currentFps: Float
        fun onPlayPause()
        fun onStep(forward: Boolean)
        fun onParallaxShift(depth: Float)
        fun onGrid()
        fun onExit()
    }

    private val handler = Handler(Looper.getMainLooper())
    private val haptics = HudHapticBridge(runtime)
    private val strip = HudCanvasRenderer()
    private val stripDispatcher = HudInteractionDispatcher(strip, StripListener())
    private val banner by lazy { VrHudBannerRenderer(runtime) }

    private var player: ExoPlayer? = null
    private val playback = HudPlaybackController(null, { host.onStep(true) }, { host.onStep(false) })
    private val tracks = HudTrackController(context) { player }
    private val subtitles = SubtitleCueController(runtime)

    private val legendRenderer = HudLegendRenderer()
    private val legend = HudLegendController(runtime, legendRenderer, ::showOwnSurface)
    private val settingsRenderer = HudSettingsRenderer()
    private val settingsModel = VrPanelSettingsModel(context, settingsRenderer)
    private val settings = HudSettingsController(runtime, settingsRenderer, ::showOwnSurface)
    private val settingsDispatcher = HudSettingsInteractionDispatcher(settingsRenderer, SettingsListener())

    private val subsOffLabel = context.getString(R.string.vr_hud_subs_off)
    private val noTracksLabel = context.getString(R.string.vr_hud_no_tracks)

    private var isAttached = false

    // The native side cannot be asked whether the quad is on screen, so the panel remembers.
    private var isStripShown = true

    // S1239: while the ray drags the seek handle the ticker stands down, or its position update would
    // pull the handle back out from under the hand.
    private var isScrubbing = false

    private var isFpsRead = false
    private var isRepaintScheduled = false
    private var detectedConfig: RenderConfig? = null

    // The volume chosen in the headset holds for every file that follows.
    private var chosenVolume: Float? = null

    // S1239: one upload is 3.7 MB, so the buffers are reused for the life of the panel. The copy goes
    // through a direct buffer: a heap one yields an all-zero texture on the device (S0290).
    private var bitmap: Bitmap? = null
    private var canvas: Canvas? = null
    private var buffer: ByteBuffer? = null
    private var bytes: ByteArray? = null

    private val ticker = HudSeekProgressTicker(handler, ::shouldTick, ::onTick)

    // S1281: the idle countdown ends in the very action of the HIDE button, so there is one hidden
    // state and one way back.
    private val autoHide = HudAutoHideController(handler, ::hideStrip)

    private val isModalOpen: Boolean get() = legend.isVisible || settings.isVisible

    val resumesPosition: Boolean get() = settingsModel.resumesPosition

    init {
        strip.audioCaption = context.getString(R.string.vr_hud_audio_label)
        strip.subsCaption = context.getString(R.string.vr_hud_subs_label)
        strip.audioTrackLabel = noTracksLabel
        strip.subtitleTrackLabel = noTracksLabel
        strip.prevLabel = context.getString(R.string.vr_hud_prev)
        strip.playLabel = context.getString(R.string.vr_hud_play)
        strip.pauseLabel = context.getString(R.string.vr_hud_pause)
        strip.nextLabel = context.getString(R.string.vr_hud_next)
        strip.volumeCaption = context.getString(R.string.vr_hud_volume_label)
        strip.depthCaption = context.getString(R.string.vr_hud_depth_label)
        strip.hideLabel = context.getString(R.string.vr_hud_hide)
        strip.exitLabel = context.getString(R.string.vr_hud_exit)
        strip.helpLabel = context.getString(R.string.vr_hud_help)
        strip.gridLabel = context.getString(R.string.vr_browse_grid)
        strip.gridButtonVisible = mode.gridButton
        legendRenderer.title = context.getString(R.string.vr_legend_title)
        legendRenderer.footer = context.getString(R.string.vr_legend_footer)
        legendRenderer.rows = legendRows()
    }

    // ---- ownership of the quad ----

    fun attach() {
        isAttached = true
        if (!isFpsRead) readFpsSetting()
    }

    /**
     * Asserts everything the native side keeps for the whole process - size, distance, visibility -
     * because the previous owner of the quad left its own values there.
     */
    fun present() {
        if (!isAttached) return
        runtime.setHudQuadDistance(settingsModel.distanceM)
        showOwnSurface()
        if (mode.strip) showLegendOnFirstEntry()
    }

    fun detach() {
        isAttached = false
        ticker.stop()
        autoHide.cancel()
        handler.removeCallbacksAndMessages(null)
        isRepaintScheduled = false
        isScrubbing = false
        legend.release()
        settings.release()
        subtitles.submitText("")
        runtime.setHudQuadDistance(VrPanelSettingsModel.DEFAULT_DISTANCE_M)
    }

    fun release() {
        detach()
        subtitles.release()
        if (!mode.strip) banner.releaseBuffers()
        bitmap?.recycle()
        bitmap = null
        canvas = null
        buffer = null
        bytes = null
    }

    // ---- what is being shown ----

    /**
     * S1218 (ADR-2): a live source has no duration, no position and no neighbour, so the seek band and
     * PREV/NEXT are not painted and their bindings do not answer either.
     */
    fun showItem(name: String, isLive: Boolean, config: RenderConfig) {
        strip.currentFilename = name
        strip.transportNavVisible = !isLive
        if (isLive) strip.seekRowVisible = false
        playback.liveMode = isLive
        refreshTracks()
        applyRenderConfig(config)
    }

    /** S1221: the name on the panel must never describe a frame that is not there. */
    fun showProblem(name: String, message: String) {
        strip.currentFilename = "$message $name"
        if (mode.strip) scheduleRepaint() else if (isAttached) banner.queueError(name, message)
    }

    /** The one funnel for a file's format; the session overrides are laid over it here. */
    fun applyRenderConfig(config: RenderConfig) {
        detectedConfig = config
        val effective = settingsModel.effective(config)
        runtime.setRenderConfig(effective.projection.value, effective.layout.value)
        strip.depthRowVisible = config.layout != StereoLayout.MONO
        if (mode.strip) scheduleRepaint() else queueBanner()
    }

    fun setPlaying(isPlaying: Boolean) {
        strip.isPlaying = isPlaying
        // S1239: a paused film has nothing to advance.
        if (isStripLive()) ticker.start() else ticker.stop()
        scheduleRepaint()
    }

    fun play() {
        playback.play()
        setPlaying(true)
    }

    fun pause() {
        playback.pause()
        setPlaying(false)
    }

    fun summon() {
        if (!isAttached || isModalOpen) return
        runtime.setHudVisible(true)
        isStripShown = true
        // The bar is stale by however long the strip was hidden.
        refreshSeekPosition()
        ticker.start()
        armAutoHide()
    }

    // ---- the player ----

    fun onPlayerChanged(newPlayer: ExoPlayer?) {
        player = newPlayer
        playback.updatePlayer(newPlayer)
        if (newPlayer == null) {
            subtitles.submitText("")
            strip.seekRowVisible = false
            ticker.stop()
        } else {
            chosenVolume?.let { newPlayer.volume = it }
            strip.volume = newPlayer.volume
            refreshSeekPosition()
            setPlaying(newPlayer.playWhenReady)
        }
    }

    fun onTracksChanged() {
        refreshTracks()
        scheduleRepaint()
    }

    fun onCues(group: CueGroup) {
        if (isAttached) subtitles.submit(group)
    }

    // ---- input ----

    fun onRay(uvX: Float, uvY: Float, isHover: Boolean, isClick: Boolean) {
        // S1223: only a real press closes the legend; on hover it would vanish before it is read.
        if (isClick && legend.dismiss()) return
        if (settings.isVisible) {
            // S1271: the hidden strip must never receive a press meant for the settings panel.
            settingsDispatcher.dispatch(uvX, uvY, isHover, isClick)
        } else {
            autoHide.poke()
            stripDispatcher.dispatch(uvX, uvY, isHover, isClick)
        }
    }

    /** Returns false for a press the panel has no use for; the host decides what it means there. */
    fun onInputEvent(type: Int): Boolean {
        // S1223: the press that closes the legend does nothing else.
        var isConsumed = legend.dismiss()
        if (!isConsumed) {
            isConsumed = true
            when (type) {
                XrInputEvent.BACK -> isConsumed = settings.dismiss()
                XrInputEvent.MENU_TOGGLE -> toggleSettings()
                XrInputEvent.HUD_SUMMON -> summon()
                XrInputEvent.SEEK_FORWARD -> playback.seekBy(SEEK_STEP_MS)
                XrInputEvent.SEEK_BACK -> playback.seekBy(-SEEK_STEP_MS)
                XrInputEvent.NEXT -> playback.next()
                XrInputEvent.PREV -> playback.prev()
                else -> isConsumed = false
            }
        }
        return isConsumed
    }

    // ---- strip, legend and settings on the shared quad ----

    /** Also the one way back after the legend or the settings let go of the quad. */
    private fun showOwnSurface() {
        if (!isAttached) return
        if (mode.strip) {
            applyStripGeometry()
        } else {
            runtime.setHudQuadSize(BANNER_QUAD_WIDTH_M, BANNER_QUAD_HEIGHT_M, BANNER_QUAD_OFFSET_Y_M)
            queueBanner()
        }
        isStripShown = true
        runtime.setHudVisible(true)
        refreshTracks()
        refreshSeekPosition()
        // Painted at once: a debounced repaint would leave the previous owner's texture stretched
        // across this quad for the length of the window.
        paintStrip()
        ticker.start()
        armAutoHide()
    }

    private fun hideStrip() {
        if (!isAttached || !host.isActive) return
        autoHide.cancel()
        runtime.setHudVisible(false)
        isStripShown = false
        ticker.stop()
    }

    private fun armAutoHide() {
        if (mode.strip && isStripShown) autoHide.arm()
    }

    private fun applyStripGeometry() {
        runtime.setHudQuadSize(
            STRIP_QUAD_WIDTH_M * settingsModel.scale,
            STRIP_QUAD_HEIGHT_M * settingsModel.scale,
            STRIP_QUAD_OFFSET_Y_M,
        )
    }

    private fun showLegend() {
        standDownForModal()
        legend.show()
    }

    private fun toggleSettings() {
        if (settings.dismiss()) return
        standDownForModal()
        fillSettings()
        settings.show()
    }

    /** S1281: the strip is not the surface the viewer is ignoring while a modal one covers it. */
    private fun standDownForModal() {
        ticker.stop()
        autoHide.cancel()
    }

    /** S1223: marked only once it is on screen, so a process death in between does not use it up. */
    private fun showLegendOnFirstEntry() {
        scope.launch {
            if (!legendPreferences.isShown() && isAttached && !isModalOpen) {
                showLegend()
                legendPreferences.markShown()
            }
        }
    }

    private fun legendRows(): List<HudLegendRenderer.LegendRow> = listOf(
        row(R.string.vr_legend_input_trigger, R.string.vr_legend_action_click),
        row(R.string.vr_legend_input_trigger_hidden, R.string.vr_legend_action_summon),
        row(R.string.vr_legend_input_stick_x, R.string.vr_legend_action_seek),
        row(R.string.vr_legend_input_grip_stick_x, R.string.vr_legend_action_file_step),
        row(R.string.vr_legend_input_stick_y, R.string.vr_legend_action_zoom),
        row(R.string.vr_legend_input_grip, R.string.vr_legend_action_move_panel),
        row(R.string.vr_legend_input_menu, R.string.vr_legend_action_settings),
        row(R.string.vr_legend_input_ax, R.string.vr_legend_action_exit),
        row(R.string.vr_legend_input_panel_buttons, R.string.vr_legend_action_panel_buttons),
    )

    private fun row(inputRes: Int, actionRes: Int) =
        HudLegendRenderer.LegendRow(context.getString(inputRes), context.getString(actionRes))

    // ---- painting ----

    /** S0964: repaints are coalesced, so a slider drag cannot become an upload per ray tick. */
    private fun scheduleRepaint() {
        if (!mode.strip || !isAttached || isRepaintScheduled) return
        isRepaintScheduled = true
        handler.postDelayed({
            isRepaintScheduled = false
            paintStrip()
        }, REPAINT_DEBOUNCE_MS)
    }

    private fun paintStrip() {
        val mayPaint = mode.strip && isAttached && host.isActive && !isModalOpen
        if (!mayPaint) return
        val target = bitmap ?: Bitmap.createBitmap(
            HudCanvasRenderer.WIDTH,
            HudCanvasRenderer.HEIGHT,
            Bitmap.Config.ARGB_8888,
        ).also { bitmap = it }
        val targetCanvas = canvas ?: Canvas(target).also { canvas = it }
        strip.render(targetCanvas)
        val size = HudCanvasRenderer.WIDTH * HudCanvasRenderer.HEIGHT * RGBA_BYTES_PER_PIXEL
        val targetBuffer = buffer ?: ByteBuffer.allocateDirect(size).also { buffer = it }
        targetBuffer.clear()
        target.copyPixelsToBuffer(targetBuffer)
        targetBuffer.rewind()
        val targetBytes = bytes ?: ByteArray(size).also { bytes = it }
        targetBuffer.get(targetBytes)
        runtime.queueHud(targetBytes, HudCanvasRenderer.WIDTH, HudCanvasRenderer.HEIGHT)
    }

    private fun queueBanner() {
        val config = detectedConfig
        if (isAttached && !isModalOpen && config != null) {
            banner.queueFilename(strip.currentFilename, config.projection, config.layout)
        }
    }

    private fun refreshTracks() {
        strip.audioTrackLabel = tracks.audioLabel(noTracksLabel)
        strip.subtitleTrackLabel = tracks.subtitleLabel(subsOffLabel, noTracksLabel)
        strip.audioRowEnabled = tracks.hasMultipleAudioTracks()
        strip.subsRowEnabled = tracks.hasSubtitleTracks()
    }

    private fun readFpsSetting() {
        isFpsRead = true
        scope.launch {
            strip.showFps = settingsReader.showFps()
            Timber.d("FMSAND-5933: immersive strip showFps=${strip.showFps}")
            if (strip.showFps) {
                scheduleRepaint()
                ticker.start()
            }
        }
    }

    private fun shouldTick(): Boolean =
        mode.strip && isAttached && isStripShown && !isModalOpen && !isScrubbing && isStripLive()

    /** A paused film has nothing to advance, but the frame rate keeps moving. */
    private fun isStripLive(): Boolean = strip.isPlaying || strip.showFps

    private fun onTick() {
        val fps = if (strip.showFps) host.currentFps.roundToInt() else strip.fps
        if (fps != strip.fps) {
            strip.fps = fps
            scheduleRepaint()
        }
        refreshSeekPosition()
    }

    /**
     * No position hides the band: a photo and a live source have none, and a handle nailed to zero
     * would invite a drag that cannot go anywhere. Nothing is repainted unless a viewer could see the
     * difference - the label moves once a second.
     */
    private fun refreshSeekPosition() {
        val position = playback.positionOrNull()
        val isVisible = position != null
        val label = position?.let { timeLabel(it.positionMs, it.durationMs) }.orEmpty()
        if (isVisible == strip.seekRowVisible && label == strip.timeLabel) return
        strip.seekRowVisible = isVisible
        strip.timeLabel = label
        strip.seekProgress = position?.let { it.positionMs.toFloat() / it.durationMs.toFloat() } ?: 0f
        scheduleRepaint()
    }

    private fun timeLabel(positionMs: Long, durationMs: Long): String {
        val elapsed = DateUtils.formatElapsedTime(TimeUnit.MILLISECONDS.toSeconds(positionMs))
        val total = DateUtils.formatElapsedTime(TimeUnit.MILLISECONDS.toSeconds(durationMs))
        return "$elapsed / $total"
    }

    private fun fillSettings() =
        settingsModel.fill(subtitlesLabel = tracks.subtitleLabel(subsOffLabel, noTracksLabel))

    private inner class StripListener : HudInteractionDispatcher.InteractionListener {
        override fun onPlayPauseClick() {
            haptics.triggerClickFeedback()
            host.onPlayPause()
        }

        override fun onNextClick() {
            haptics.triggerClickFeedback()
            playback.next()
        }

        override fun onPrevClick() {
            haptics.triggerClickFeedback()
            playback.prev()
        }

        override fun onVolumeChanged(volume: Float) {
            chosenVolume = volume
            playback.setVolume(volume)
            scheduleRepaint()
        }

        override fun onDepthChanged(depth: Float) {
            host.onParallaxShift(depth)
            scheduleRepaint()
        }

        override fun onHoverStateChanged(isHovered: Boolean) = haptics.triggerHoverFeedback()

        override fun onAudioTrackCycle(step: Int) {
            haptics.triggerClickFeedback()
            tracks.cycleAudio(step) { onTracksChanged() }
        }

        override fun onSubtitleTrackCycle(step: Int) {
            haptics.triggerClickFeedback()
            tracks.cycleSubtitle(step) { onTracksChanged() }
        }

        override fun onSeekPreview(fraction: Float) {
            isScrubbing = true
            val durationMs = playback.positionOrNull()?.durationMs ?: return
            strip.timeLabel = timeLabel((durationMs * fraction).toLong(), durationMs)
            scheduleRepaint()
        }

        override fun onSeekCommit(fraction: Float) {
            isScrubbing = false
            haptics.triggerClickFeedback()
            playback.seekToFraction(fraction)
            ticker.start()
        }

        override fun onHideClick() {
            haptics.triggerClickFeedback()
            hideStrip()
        }

        override fun onHelpClick() {
            haptics.triggerClickFeedback()
            showLegend()
        }

        override fun onGridClick() {
            haptics.triggerClickFeedback()
            host.onGrid()
        }

        override fun onExitClick() {
            haptics.triggerClickFeedback()
            host.onExit()
        }
    }

    private inner class SettingsListener : HudSettingsInteractionDispatcher.SettingsListener {
        override fun onLayoutCycle(step: Int) = changeFormat { settingsModel.cycleLayout(step) }

        override fun onProjectionCycle(step: Int) = changeFormat { settingsModel.cycleProjection(step) }

        override fun onDistanceChanged(value: Float) {
            settingsModel.setDistance(value)
            // The settings panel sits on the same quad, so the distance is seen as it moves.
            runtime.setHudQuadDistance(settingsModel.distanceM)
            settings.requestRepaint()
        }

        override fun onSizeChanged(value: Float) {
            settingsModel.setScale(value)
            // The strip takes the same scale when it gets the quad back.
            runtime.setHudQuadSize(
                HudSettingsController.QUAD_WIDTH_M * settingsModel.scale,
                HudSettingsController.QUAD_HEIGHT_M * settingsModel.scale,
                HudSettingsController.QUAD_OFFSET_Y_M,
            )
            settings.requestRepaint()
        }

        override fun onSubtitlesCycle(step: Int) {
            haptics.triggerClickFeedback()
            tracks.cycleSubtitle(step) {
                onTracksChanged()
                repaintSettings()
            }
        }

        override fun onResumeCycle(step: Int) {
            haptics.triggerClickFeedback()
            settingsModel.toggleResume()
            repaintSettings()
        }

        override fun onHoverStateChanged(isHovered: Boolean) {
            haptics.triggerHoverFeedback()
            settings.requestRepaint()
        }

        private fun changeFormat(change: () -> Unit) {
            haptics.triggerClickFeedback()
            change()
            detectedConfig?.let { applyRenderConfig(it) }
            repaintSettings()
        }

        private fun repaintSettings() {
            fillSettings()
            settings.requestRepaint()
        }
    }

    private companion object {
        // S1240: one thumbstick deflection is one step; the number is the one docs/VR_CONTROLS.md states.
        const val SEEK_STEP_MS = 10_000L

        const val REPAINT_DEBOUNCE_MS = 100L
        const val RGBA_BYTES_PER_PIXEL = 4

        // S1228 (owner, in-headset): 1.40x0.197 m matches the 2560x360 canvas and keeps the text about
        // 0.028 m tall at the watching distance. The strip hangs below the gaze ray and clears the
        // subtitle quad, which spans -0.5625..-0.4375 m.
        const val STRIP_QUAD_WIDTH_M = 1.40f
        const val STRIP_QUAD_HEIGHT_M = 0.197f
        const val STRIP_QUAD_OFFSET_Y_M = -0.30f

        // The banner of the diagnostic list stays centred: it is meant to land on screenshots.
        const val BANNER_QUAD_WIDTH_M = 0.3f
        const val BANNER_QUAD_HEIGHT_M = 0.113f
        const val BANNER_QUAD_OFFSET_Y_M = 0.0f
    }
}
