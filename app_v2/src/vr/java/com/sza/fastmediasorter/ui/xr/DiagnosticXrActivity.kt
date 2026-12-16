package com.sza.fastmediasorter.ui.xr

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.OpenableColumns
import android.text.format.DateUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.annotation.Keep
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.core.util.LocaleHelper
import com.sza.fastmediasorter.core.xr.VrLaunchInput
import com.sza.fastmediasorter.core.xr.VrLaunchMode
import com.sza.fastmediasorter.core.xr.VrLaunchPayloadHolder
import com.sza.fastmediasorter.core.xr.VrLaunchResult
import com.sza.fastmediasorter.core.xr.VrLaunchSourceKind
import com.sza.fastmediasorter.core.xr.VrLaunchUnavailableReason
import com.sza.fastmediasorter.core.xr.VrLegendPreferences
import com.sza.fastmediasorter.core.xr.VrMediaType
import com.sza.fastmediasorter.core.xr.VrPanelReturnTarget
import com.sza.fastmediasorter.core.xr.VrPlaylistEntry
import com.sza.fastmediasorter.core.xr.input.DiagnosticXrInputExitHandler
import com.sza.fastmediasorter.core.xr.runtime.DiagnosticXrNativeResult
import com.sza.fastmediasorter.core.xr.runtime.DiagnosticXrRuntime
import com.sza.fastmediasorter.ui.player.StereoDetector
import com.sza.fastmediasorter.ui.xr.helpers.HudAutoHideController
import com.sza.fastmediasorter.ui.xr.helpers.HudCanvasRenderer
import com.sza.fastmediasorter.ui.xr.helpers.HudHapticBridge
import com.sza.fastmediasorter.ui.xr.helpers.HudInteractionDispatcher
import com.sza.fastmediasorter.ui.xr.helpers.HudLegendController
import com.sza.fastmediasorter.ui.xr.helpers.HudLegendRenderer
import com.sza.fastmediasorter.ui.xr.helpers.HudPlaybackController
import com.sza.fastmediasorter.ui.xr.helpers.HudSeekProgressTicker
import com.sza.fastmediasorter.ui.xr.helpers.HudSettingsController
import com.sza.fastmediasorter.ui.xr.helpers.HudSettingsInteractionDispatcher
import com.sza.fastmediasorter.ui.xr.helpers.HudSettingsRenderer
import com.sza.fastmediasorter.ui.xr.helpers.HudTrackController
import com.sza.fastmediasorter.ui.xr.helpers.ProjectionType
import com.sza.fastmediasorter.ui.xr.helpers.RenderConfig
import com.sza.fastmediasorter.ui.xr.helpers.StereoLayout
import com.sza.fastmediasorter.ui.xr.helpers.SubtitleCueController
import com.sza.fastmediasorter.ui.xr.helpers.VrDiagnosticPlaybackController
import com.sza.fastmediasorter.ui.xr.helpers.VrHudBannerRenderer
import com.sza.fastmediasorter.ui.xr.helpers.VrPanelReturnDispatcher
import com.sza.fastmediasorter.ui.xr.helpers.VrStereoConfigResolver
import com.sza.fastmediasorter.ui.xr.helpers.VrTextureDecoder
import com.sza.fastmediasorter.utils.applySystemBarInsetPadding
import dagger.Lazy
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import javax.inject.Inject

/** S0282: dedicated OpenXR session host Activity with dynamic playlist. */
@AndroidEntryPoint
class DiagnosticXrActivity : ComponentActivity(), SurfaceHolder.Callback {
    // S2930: BaseActivity is generic over a ViewBinding, so the locale wrapper is applied directly here.
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.applyLocale(newBase))
    }

    @Inject lateinit var runtimeProvider: Lazy<DiagnosticXrRuntime>

    private val runtime: DiagnosticXrRuntime
        get() = runtimeProvider.get()

    @Inject lateinit var exitHandler: DiagnosticXrInputExitHandler

    @Inject lateinit var payloadHolder: VrLaunchPayloadHolder

    // S1223: remembers whether the one-time controls legend has already been shown on this install.
    @Inject lateinit var legendPreferences: VrLegendPreferences

    // S0771: the immersive renderer must agree with the 2D panel on stereo layout. Reuse the panel
    // player's shared classifier instead of a second, divergent filename parser (see VrStereoConfigResolver).
    @Inject lateinit var stereoDetector: StereoDetector

    @Inject @IoDispatcher
    lateinit var ioDispatcher: CoroutineDispatcher

    // S0989: filename -> projection/layout resolution extracted to a dedicated helper.
    private val stereoConfigResolver by lazy { VrStereoConfigResolver(stereoDetector) }

    // S0989: always-on HUD banner rendering (filename/error) extracted to a dedicated helper.
    private val hudBanner by lazy { VrHudBannerRenderer(runtime) }

    // S0989: image texture decoding (budget sampling, Glide pool, RGBA copy) extracted to a helper.
    private val textureDecoder by lazy { VrTextureDecoder(applicationContext, ioDispatcher) }

    private var renderThread: DiagnosticXrRenderThread? = null
    private lateinit var surfaceView: SurfaceView

    // S0382 Phase 04: 2D loading indicator shown over the SurfaceView while the initial frame
    // decodes off the main thread; removed when the immersive session becomes ready (first frame).
    private var loadingOverlay: View? = null

    // Completed when the Activity gains window focus. Render thread awaits this before calling
    // nativeStartSession so that HzOS has registered the volumetric window by that time.
    // Created once here for the cold start and re-armed on teardown in shutdownRenderThreadSync
    // (NOT in maybeStartRenderThread): a same-Activity re-resume starts a fresh render thread, and
    // without re-arming it would await an already-completed deferred and skip the window-focus wait.
    private var windowFocusedDeferred = CompletableDeferred<Unit>()

    // S0964: panel-sized twin of the banner buffer (see reusablePanelHudBuffer field note).
    @Synchronized
    private fun getReusablePanelHudBuffer(): ByteBuffer {
        val size = HudCanvasRenderer.WIDTH * HudCanvasRenderer.HEIGHT * RGBA_BYTES_PER_PIXEL
        val current = reusablePanelHudBuffer
        if (current != null) {
            current.clear()
            return current
        }
        val newBuffer = ByteBuffer.allocateDirect(size)
        reusablePanelHudBuffer = newBuffer
        return newBuffer
    }

    // Dynamic Playlist
    // S1233: an item carries its media type rather than leaving the host to sniff the extension.
    // Three separate guesses used to disagree: the image branch accepted only jpg/jpeg/png, and
    // isVideoFilename knows only mp4/mkv, so webp/heic went to ExoPlayer and mov/webm never restarted
    // on session-ready. The caller reads the type off the domain model, so nothing has to guess.
    // S1218: the item carries a source rather than a File - a live channel has no file to carry.
    private data class PlaylistItem(val source: VrPlaybackSource, val mediaType: VrMediaType)

    private var mediaPlaylist: List<PlaylistItem> = emptyList()
    private var currentPlaylistIndex: Int = -1
    private var resolvedContentDisplayName: String? = null
    private var pausedBySessionFocusLoss = false

    // Kept per navigation so a slow decode or metadata read of a slide already left cannot land
    // on the quad after the one the banner now names.
    private var imageLoadJob: Job? = null
    private var stereoMetadataJob: Job? = null

    // S0989: immersive ExoPlayer ownership + teardown extracted to a dedicated controller (not
    // HudPlaybackController, which is the transport-button wrapper). Lazy so the preflight-failure
    // path that never reaches proceedWithInitialization can still release() safely from onPause.
    private val playbackCtrl by lazy {
        VrDiagnosticPlaybackController(
            context = this,
            runtime = runtime,
            // S1271 (04.3): the resume-position control gates the handoff snapshot for this
            // session only. The launch snapshot stays the single resume-state source; disabled
            // means "start from the beginning", never a persisted preference.
            snapshotProvider = { if (resumeFromLastPosition) launchInput.snapshot else null },
            runOnUiThread = { block -> runOnUiThread(block) },
            isHostActive = { !isFinishing && !isDestroyed },
            callbacks = VrDiagnosticPlaybackController.Callbacks(
                onSurfaceUnavailable = { hudRenderer.isPlaying = false },
                onError = { name, shortErr -> hudBanner.queueError(name, shortErr) },
                onTracksChanged = ::refreshTrackRowsAndRepaint,
                onCues = { cueGroup -> subtitleController?.submit(cueGroup) },
                onPlayerChanged = { p ->
                    if (::playbackController.isInitialized) playbackController.updatePlayer(p)
                    if (p != null) {
                        hudRenderer.isPlaying = p.playWhenReady
                        hudRenderer.volume = p.volume
                        // S1239: one hook covers both playback entry points - the fresh start and the
                        // deferred restart once the native session is ready. Duration is still unset
                        // this early, so the band appears on the first tick that finds it.
                        refreshSeekPosition()
                        seekTicker.start()
                    } else {
                        subtitleController?.submitText("")
                        seekTicker.stop()
                        // S1239: release() also runs on the preflight-failure path, which returns from
                        // onCreate before proceedWithInitialization assigns the HUD - the same reason
                        // updatePlayer above is guarded.
                        if (::hudRenderer.isInitialized) hudRenderer.seekRowVisible = false
                    }
                },
            ),
        )
    }

    @Volatile private var sessionReady: Boolean = false

    // S0382 Phase 04: gates render-thread start until the off-main-thread initial decode has
    // populated the texture buffer. The render thread takes the buffer by value at construction,
    // so starting before this is set could present an empty/black first frame.
    @Volatile private var initialDecodeComplete: Boolean = false

    // VR HUD Helpers
    private lateinit var hudRenderer: HudCanvasRenderer
    private lateinit var interactionDispatcher: HudInteractionDispatcher
    private lateinit var playbackController: HudPlaybackController
    private lateinit var hapticBridge: HudHapticBridge

    // S0964: track rows on the interactive panel (FILE_URI launches only).
    private lateinit var trackController: HudTrackController

    // S1223: Context-free like HudCanvasRenderer, so its captions are injected below.
    private val legendRenderer = HudLegendRenderer()

    // S1223: created in proceedWithInitialization rather than lazily - the preflight-failure path
    // returns from onCreate before that point and must not allocate a legend only to release it.
    private var legendController: HudLegendController? = null

    // S0986: renders selected subtitle-track cues onto the lower-third immersive quad.
    private var subtitleController: SubtitleCueController? = null
    private var hudSubsOffLabel: String = ""
    private var hudNoTracksLabel: String = ""

    // S1271: the settings panel - second interactive owner of the single HUD channel, modal over
    // the strip. Controller created in proceedWithInitialization like the legend's.
    private val settingsRenderer = HudSettingsRenderer()
    private var settingsController: HudSettingsController? = null
    private lateinit var settingsDispatcher: HudSettingsInteractionDispatcher

    // S1271 (Q4): the five panel values are immersive-session scoped - fields, never persistence.
    // Null override = keep the per-file detection (VrStereoConfigResolver).
    private var layoutOverride: StereoLayout? = null
    private var projectionOverride: ProjectionType? = null
    private var lastAutoConfig: RenderConfig? = null
    private var stripQuadScale = 1.0f
    private var hudQuadDistanceM = HUD_QUAD_DEFAULT_DISTANCE_M
    private var resumeFromLastPosition = true

    // S0964: panel repaints are debounced so a volume-slider drag (per ray-tick callbacks)
    // cannot turn into a per-frame queueHud storm (S0290 rule: state-driven uploads only).
    private val hudRepaintHandler = Handler(Looper.getMainLooper())
    private var hudRepaintScheduled = false

    // S1239: `runtime.setHudVisible` is write-only on the native side, so the seek ticker cannot
    // ask whether the strip is on screen - the host has to remember.
    private var hudVisible = true

    // S1239: raised for the length of a ray drag on the seek band. While it is set the ticker
    // stands down, which is what stops the classic seek-bar race where the periodic position
    // update yanks the handle back out from under the user's hand.
    private var isScrubbingSeek = false

    // S1239: the strip's only periodic repaint. Lazy because its predicate reads hudRenderer,
    // which proceedWithInitialization assigns.
    private val seekTicker by lazy {
        HudSeekProgressTicker(
            handler = hudRepaintHandler,
            shouldRun = { isPanelHudMode() && hudVisible && hudRenderer.isPlaying && !isScrubbingSeek },
            onTick = ::refreshSeekPosition,
        )
    }

    // S1281: the idle countdown. Its expiry runs [hideHudStrip], the very action the HIDE button
    // performs, so the app has one hidden state and one way back rather than two.
    private val hudAutoHide = HudAutoHideController(hudRepaintHandler) { hideHudStrip() }

    // S0964: the panel copy buffer is deliberately separate from VrTextureDecoder's direct buffer -
    // image decodes use that one from Dispatchers.IO while panel repaints run on main, and the buffer
    // CONTENT is written outside the @Synchronized getter, so sharing would race.
    @Volatile private var reusablePanelHudBuffer: ByteBuffer? = null

    // Dynamic HUD Canvas buffers (S0964: RGBA copies go through reusablePanelHudBuffer; the old
    // hudRgbaBytes field from the removed S0290 per-frame path was dead and is gone).
    private var hudBitmap: Bitmap? = null
    private var hudCanvas: Canvas? = null

    // S1239: queueHud takes a ByteArray, so every repaint used to allocate a fresh 3.7 MB one.
    // Harmless while repaints were state-driven; the seek bar's 1 Hz tick would turn it into
    // 3.7 MB/s of garbage on a 512 MB-heap headset, so the array is reused like the buffer above.
    private var reusablePanelHudBytes: ByteArray? = null

    private lateinit var launchInput: VrLaunchInput
    private lateinit var returnTarget: VrPanelReturnTarget

    // S0989: exit/return playbook extracted to a dedicated dispatcher. Lazy + launchInput guarded so
    // the onCreate preflight-failure path (before launchInput is assigned) still delivers a return.
    private val returnDispatcher by lazy {
        VrPanelReturnDispatcher(
            activity = this,
            payloadHolder = payloadHolder,
            returnTargetProvider = { returnTarget },
            launchInputProvider = { if (::launchInput.isInitialized) launchInput else null },
            playerProvider = { playbackCtrl.player },
        )
    }

    // Decoded asset, owned by the Activity until handed off to the render thread.
    private var textureBytes: ByteArray = ByteArray(0)
    private var textureWidth: Int = 0
    private var textureHeight: Int = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        // S0295 Phase 02: shared transport parsing now lives in DiagnosticXrLaunchArgs so the
        // host stays focused on OpenXR session lifecycle rather than intent plumbing.
        when (
            val parsed = DiagnosticXrLaunchArgs.parse(
                intent,
                payloadHolder = payloadHolder,
                defaultReturnTarget = VrPanelReturnTarget.Settings(MEDIA_SETTINGS_TAB_INDEX),
            )
        ) {
            is DiagnosticXrLaunchArgs.PreflightFailure -> {
                Timber.w("DiagnosticXrActivity: preflight failure ${parsed.unavailable.reason}")
                launchInput = VrLaunchInput(
                    launchMode = VrLaunchMode.DIAGNOSTIC_PLAYLIST,
                    mediaType = VrMediaType.IMAGE,
                )
                returnTarget = VrPanelReturnTarget.Settings(MEDIA_SETTINGS_TAB_INDEX)
                returnDispatcher.deliverReturnAndFinish(parsed.unavailable)
                return
            }
            is DiagnosticXrLaunchArgs.Parsed -> {
                launchInput = parsed.input
                returnTarget = parsed.returnTarget
            }
        }

        if (!runtime.isNativeAvailable) {
            Timber.w("DiagnosticXrActivity: native runtime unavailable, finishing")
            returnDispatcher.deliverReturnAndFinish(VrLaunchResult.Unavailable(VrLaunchUnavailableReason.NoRuntime))
            return
        }

        // Main.immediate keeps every other launch shape synchronous; only a content-URI image
        // suspends, for a copy a slow provider could otherwise stretch into an ANR before a frame.
        lifecycleScope.launch {
            materialiseContentLaunchUri()
            if (prepareLaunchMedia()) checkHandTrackingPermission()
        }
    }

    private fun checkHandTrackingPermission() {
        val permission = "com.oculus.permission.HAND_TRACKING"
        if (androidx.core.content.ContextCompat.checkSelfPermission(this, permission) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            androidx.core.app.ActivityCompat.requestPermissions(
                this,
                arrayOf(permission),
                REQUEST_CODE_HAND_TRACKING
            )
        } else {
            proceedWithInitialization()
        }
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_CODE_HAND_TRACKING) {
            if (grantResults.isEmpty() || grantResults[0] != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                Timber.w("DiagnosticXrActivity: com.oculus.permission.HAND_TRACKING denied; hand tracking may not work")
            }
            proceedWithInitialization()
        }
    }

    private fun proceedWithInitialization() {
        // 1. Initialize VR HUD Canvas buffers and helpers (Step 03.2)
        hudRenderer = HudCanvasRenderer()
        hapticBridge = HudHapticBridge(runtime)
        playbackController = HudPlaybackController(null, ::navigateToNextMedia, ::navigateToPrevMedia)
        // S0964: track rows mirror the 2D video dialog composition on top of the shared
        // VideoTrackSelectionManager primitives (epic S0773 ADR-3).
        trackController = HudTrackController(this) { playbackCtrl.player }
        subtitleController = SubtitleCueController(runtime)
        hudSubsOffLabel = getString(R.string.vr_hud_subs_off)
        hudNoTracksLabel = getString(R.string.vr_hud_no_tracks)
        hudRenderer.audioCaption = getString(R.string.vr_hud_audio_label)
        hudRenderer.subsCaption = getString(R.string.vr_hud_subs_label)
        hudRenderer.audioTrackLabel = hudNoTracksLabel
        hudRenderer.subtitleTrackLabel = hudNoTracksLabel
        hudRenderer.prevLabel = getString(R.string.vr_hud_prev)
        hudRenderer.playLabel = getString(R.string.vr_hud_play)
        hudRenderer.pauseLabel = getString(R.string.vr_hud_pause)
        hudRenderer.nextLabel = getString(R.string.vr_hud_next)
        hudRenderer.volumeCaption = getString(R.string.vr_hud_volume_label)
        hudRenderer.depthCaption = getString(R.string.vr_hud_depth_label)
        hudRenderer.hideLabel = getString(R.string.vr_hud_hide)
        hudRenderer.exitLabel = getString(R.string.vr_hud_exit)
        hudRenderer.helpLabel = getString(R.string.vr_hud_help)
        legendRenderer.title = getString(R.string.vr_legend_title)
        legendRenderer.footer = getString(R.string.vr_legend_footer)
        legendRenderer.rows = buildLegendRows()
        legendController = HudLegendController(runtime, legendRenderer, ::restoreStripAfterLegend)

        // S1271: settings panel - captions injected localized, controller owns the channel while
        // visible, and the dispatcher below is consulted only while the panel is the quad owner.
        settingsRenderer.title = getString(R.string.vr_settings_title)
        settingsRenderer.footer = getString(R.string.vr_settings_footer)
        settingsRenderer.layoutCaption = getString(R.string.vr_settings_layout)
        settingsRenderer.projectionCaption = getString(R.string.vr_settings_projection)
        settingsRenderer.distanceCaption = getString(R.string.vr_settings_distance)
        settingsRenderer.sizeCaption = getString(R.string.vr_settings_size)
        settingsRenderer.subtitlesCaption = getString(R.string.vr_settings_subtitles)
        settingsRenderer.resumeCaption = getString(R.string.vr_settings_resume)
        settingsController = HudSettingsController(runtime, settingsRenderer, ::restoreStripAfterSettings)
        settingsDispatcher = HudSettingsInteractionDispatcher(settingsRenderer, buildSettingsListener())

        val hudInteractionListener = object : HudInteractionDispatcher.InteractionListener {
            override fun onPlayPauseClick() {
                hapticBridge.triggerClickFeedback()
                hudRenderer.isPlaying = !hudRenderer.isPlaying
                if (hudRenderer.isPlaying) playbackController.play() else playbackController.pause()
                // S1239: a paused film has nothing to advance, so the tick stands down until play.
                if (hudRenderer.isPlaying) seekTicker.start() else seekTicker.stop()
                scheduleHudPanelRepaint()
            }
            override fun onNextClick() {
                hapticBridge.triggerClickFeedback()
                playbackController.next()
            }
            override fun onPrevClick() {
                hapticBridge.triggerClickFeedback()
                playbackController.prev()
            }
            override fun onVolumeChanged(volume: Float) {
                playbackController.setVolume(volume)
                scheduleHudPanelRepaint()
            }
            override fun onDepthChanged(depth: Float) {
                // S0283 Parallax Stereo-depth wiring (0.0 to 1.0 translates to horizontal shift in GLES uniform) Let's store this in a static/dynamic property. The rendering thread can read it or we set it. We will set this on the renderThread directly.
                renderThread?.setParallaxShift(depth)
                scheduleHudPanelRepaint()
            }
            override fun onHoverStateChanged(isHovered: Boolean) {
                hapticBridge.triggerHoverFeedback()
            }
            override fun onAudioTrackCycle(step: Int) {
                hapticBridge.triggerClickFeedback()
                trackController.cycleAudio(step) { refreshTrackRowsAndRepaint() }
            }
            override fun onSubtitleTrackCycle(step: Int) {
                hapticBridge.triggerClickFeedback()
                trackController.cycleSubtitle(step) { refreshTrackRowsAndRepaint() }
            }
            override fun onSeekPreview(fraction: Float) {
                // S1239: preview only - the label follows the handle, the player does not move yet.
                isScrubbingSeek = true
                val position = playbackController.positionOrNull() ?: return
                hudRenderer.timeLabel =
                    seekTimeLabel((position.durationMs * fraction).toLong(), position.durationMs)
                scheduleHudPanelRepaint()
            }

            override fun onSeekCommit(fraction: Float) {
                isScrubbingSeek = false
                hapticBridge.triggerClickFeedback()
                playbackController.seekToFraction(fraction)
                seekTicker.start()
            }

            override fun onHideClick() {
                hapticBridge.triggerClickFeedback()
                hideHudStrip()
            }
            override fun onHelpClick() {
                hapticBridge.triggerClickFeedback()
                showLegend()
            }
            override fun onExitClick() {
                hapticBridge.triggerClickFeedback()
                // S1232: must go through the render thread, not straight to the return dispatcher.
                // Finishing the Activity while the native session still runs skips the EGL/OpenXR
                // teardown and the next entry fails as AlreadyRunning. requestExit unwinds the
                // frame loop; onRenderThreadExit then delivers the return.
                renderThread?.requestExit()
            }
        }
        interactionDispatcher = HudInteractionDispatcher(hudRenderer, hudInteractionListener)

        hudBitmap = Bitmap.createBitmap(HudCanvasRenderer.WIDTH, HudCanvasRenderer.HEIGHT, Bitmap.Config.ARGB_8888)
        hudCanvas = Canvas(hudBitmap!!)

        surfaceView = SurfaceView(this).apply {
            isFocusable = true
            isFocusableInTouchMode = true
            holder.addCallback(this@DiagnosticXrActivity)
        }
        val contentRoot = FrameLayout(this).apply {
            addView(
                surfaceView,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                ),
            )
        }
        setContentView(contentRoot)
        surfaceView.requestFocus()
        showInitialLoadingOverlay(contentRoot)

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    Timber.d("DiagnosticXrActivity: onBackPressed -> requesting exit")
                    renderThread?.requestExit()
                        ?: returnDispatcher.deliverReturnAndFinish(VrLaunchResult.CancelledByUser)
                }
            }
        )

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                exitHandler.exitRequested.collect { reason ->
                    Timber.d("exit signalled by $reason")
                    renderThread?.requestExit()
                }
            }
        }

        // S0382 Phase 04: the initial frame is decoded off the main thread; the render thread is
        // gated on initialDecodeComplete so the first render never starts with an empty buffer.
        lifecycleScope.launch {
            if (!prepareInitialFrame()) return@launch
            initialDecodeComplete = true
            maybeStartRenderThread("initialDecodeComplete")
        }
    }

    /**
     * S0382 Phase 04: off-main-thread initial frame preparation. Tries to decode the first
     * playlist image; on failure falls back to the bundled asset, mirroring the prior synchronous
     * decision tree. Returns false only when a terminal failure path has already delivered a
     * return result and finished the Activity, so the caller must not start the render thread.
     */
    private fun isDecodableImageItem(item: PlaylistItem?): Boolean {
        if (item == null || item.mediaType != VrMediaType.IMAGE) return false
        return item.source is VrPlaybackSource.LocalFile || item.source is VrPlaybackSource.ContentUri
    }

    private suspend fun prepareInitialFrame(): Boolean {
        // S1233: the launched item is the one at currentPlaylistIndex, not the head of the list -
        // entering immersive on the tenth file of a folder used to decode the first one instead.
        // The image/video decision now comes from the carried type rather than an extension whitelist
        // that rejected webp and heic.
        val firstItem = mediaPlaylist.getOrNull(currentPlaylistIndex)
        if (isDecodableImageItem(firstItem)) {
            val firstSource = firstItem!!.source
            if (decodeImageToActivityBytes(firstSource)) return true
            if (launchInput.launchMode == VrLaunchMode.FILE_URI) {
                Timber.w("Failed to decode initial launch image %s, returning DecoderFailed", firstSource.displayName)
                returnDispatcher.deliverReturnAndFinish(
                    VrLaunchResult.Unavailable(VrLaunchUnavailableReason.DecoderFailed)
                )
                return false
            }
            Timber.w("Failed to decode initial image %s, falling back to bundled", firstSource.displayName)
        }
        if (decodeBundledAsset()) return true
        Timber.w("Failed to decode bundled fallback asset; returning DecoderFailed")
        returnDispatcher.deliverReturnAndFinish(VrLaunchResult.Unavailable(VrLaunchUnavailableReason.DecoderFailed))
        return false
    }

    /**
     * S0382 Phase 04 (§6.2, owner via /ui-clarify): show a 2D loading indicator over the
     * SurfaceView while the initial frame decodes off the main thread. Removed by
     * [dismissInitialLoadingOverlay] when the immersive session becomes ready (first frame).
     */
    private fun showInitialLoadingOverlay(root: FrameLayout) {
        val overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            isClickable = true
            setBackgroundColor(Color.argb(220, 8, 8, 16))
            addView(
                ProgressBar(this@DiagnosticXrActivity).apply { isIndeterminate = true },
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
            addView(
                TextView(this@DiagnosticXrActivity).apply {
                    text = getString(R.string.vr_immersive_preparing)
                    setTextColor(Color.WHITE)
                    textSize = 18f
                    gravity = Gravity.CENTER
                    setPadding(0, 32, 0, 0)
                },
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
            // CLAUDE.md Rule 18: keep the indicator inside system-bar / cutout safe bounds.
            applySystemBarInsetPadding()
        }
        root.addView(
            overlay,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        loadingOverlay = overlay
    }

    private fun dismissInitialLoadingOverlay() {
        val overlay = loadingOverlay ?: return
        (overlay.parent as? ViewGroup)?.removeView(overlay)
        loadingOverlay = null
    }

    private fun prepareLaunchMedia(): Boolean {
        // S0296 Phase 02 step 02.2: VIDEO is now supported in immerse; GIF remains out of scope and short-circuits.
        if (launchInput.launchMode == VrLaunchMode.FILE_URI &&
            launchInput.mediaType == VrMediaType.GIF
        ) {
            Timber.w("DiagnosticXrActivity: mediaType=${launchInput.mediaType} not yet supported in immerse")
            returnDispatcher.deliverReturnAndFinish(
                VrLaunchResult.Unavailable(VrLaunchUnavailableReason.NotYetSupported)
            )
            return false
        }
        // S1233: the launched item is no longer always index 0, so the list and the starting index
        // are decided together rather than the index being assumed afterwards.
        val prepared: Pair<List<PlaylistItem>, Int> = when (launchInput.launchMode) {
            VrLaunchMode.DIAGNOSTIC_PLAYLIST -> scanMediaFiles() to 0
            // S1218: a live channel is resolved by kind, not by walking the file resolvers - it has
            // nothing on disk to find and, per strategic §6 Q2, no neighbouring item to navigate to,
            // so the carried-playlist resolver is skipped entirely rather than asked and refused.
            VrLaunchMode.FILE_URI -> if (launchInput.sourceKind == VrLaunchSourceKind.NETWORK_STREAM) {
                val address = runCatching { launchInput.requireFileUriString() }.getOrNull()
                if (address.isNullOrBlank()) {
                    Timber.w("DiagnosticXrActivity: network launch carries no address")
                    returnDispatcher.deliverReturnAndFinish(
                        VrLaunchResult.Unavailable(VrLaunchUnavailableReason.InvalidUri)
                    )
                    return false
                }
                val stream = VrPlaybackSource.NetworkStream(address, launchInput.displayTitle.orEmpty())
                listOf(PlaylistItem(stream, launchInput.mediaType)) to 0
            } else {
                val launchSource = resolveSingleLaunchSource(launchInput)
                if (launchSource == null) {
                    Timber.w("DiagnosticXrActivity: invalid launch fileUriString=%s", launchInput.fileUriString)
                    returnDispatcher.deliverReturnAndFinish(
                        VrLaunchResult.Unavailable(VrLaunchUnavailableReason.InvalidUri)
                    )
                    return false
                }
                Timber.d("FMSAND-5595: prepareLaunchMedia source=%s", launchSource.displayName)
                // S1233: the caller may hand over the surrounding resource list so PREV/NEXT have
                // somewhere to go. Absent or unusable, this stays the single-element list it was.
                resolveCarriedPlaylist(launchInput)
                    ?: (listOf(PlaylistItem(launchSource, launchInput.mediaType)) to 0)
            }
            // S0963: RESOURCE_BROWSE is owned by ImmersiveBrowseActivity; the gateway never routes it
            // here. Reject defensively rather than scanning the diagnostic test folder.
            VrLaunchMode.RESOURCE_BROWSE -> {
                Timber.w("DiagnosticXrActivity: RESOURCE_BROWSE not handled by the diagnostic host")
                returnDispatcher.deliverReturnAndFinish(
                    VrLaunchResult.Unavailable(VrLaunchUnavailableReason.NotYetSupported)
                )
                return false
            }
        }
        mediaPlaylist = prepared.first
        currentPlaylistIndex = if (mediaPlaylist.isEmpty()) -1 else prepared.second
        return true
    }

    /**
     * S1233: turn the caller's ordered entries into openable items, paired with the launched item's
     * index inside the surviving list. Null means "no usable list" - the caller either sent none, sent
     * one too short to navigate, or the launched entry itself does not resolve here.
     *
     * Resolution is deliberately narrower than [resolveSingleLaunchFile]: it never materialises a
     * `content://` entry, because doing that for a whole list would copy the entire folder into the
     * cache at launch. [PlayerVrLaunchManager] only hands over local paths, so nothing is lost.
     */
    private fun resolveCarriedPlaylist(input: VrLaunchInput): Pair<List<PlaylistItem>, Int>? {
        if (input.playlist.size < MIN_NAVIGABLE_PLAYLIST_SIZE) return null
        val items = mutableListOf<PlaylistItem>()
        var launchedIndex = -1
        input.playlist.forEachIndexed { index, entry ->
            val source = resolvePlaylistEntrySource(entry) ?: return@forEachIndexed
            if (index == input.playlistIndex) launchedIndex = items.size
            items += PlaylistItem(source, entry.mediaType)
        }
        // A list whose launched entry vanished (deleted between launch and here) would start playback
        // on an unrelated file, which is worse than not navigating at all.
        val usable = launchedIndex >= 0 && items.size >= MIN_NAVIGABLE_PLAYLIST_SIZE
        if (!usable) {
            Timber.w("Carried playlist unusable (resolved=${items.size}, launchedIndex=$launchedIndex)")
        }
        return if (usable) items to launchedIndex else null
    }

    private fun resolvePlaylistEntrySource(entry: VrPlaylistEntry): VrPlaybackSource? {
        val uri = Uri.parse(entry.fileUriString)
        return when {
            uri.scheme == "file" -> uri.path?.let(::File)?.takeIf { it.isFile }?.let { file ->
                VrPlaybackSource.LocalFile(file, entry.displayTitle)
            }
            uri.scheme.isNullOrBlank() -> File(entry.fileUriString).takeIf { it.isFile }?.let { file ->
                VrPlaybackSource.LocalFile(file, entry.displayTitle)
            }
            uri.scheme == "content" -> {
                val title = entry.displayTitle?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment.orEmpty()
                VrPlaybackSource.ContentUri(entry.fileUriString, title)
            }
            else -> null
        }
    }

    private fun resolveSingleLaunchSource(input: VrLaunchInput): VrPlaybackSource? {
        val uriString = runCatching { input.requireFileUriString() }.getOrNull() ?: return null
        val uri = Uri.parse(uriString)
        return when {
            uri.scheme == "file" -> uri.path?.let(::File)?.takeIf { it.isFile }?.let { file ->
                VrPlaybackSource.LocalFile(file, input.displayTitle)
            }
            uri.scheme.isNullOrBlank() -> File(uriString).takeIf { it.isFile }?.let { file ->
                VrPlaybackSource.LocalFile(file, input.displayTitle)
            }
            uri.scheme == "content" -> {
                val title = resolvedContentDisplayName
                    ?: input.displayTitle?.takeIf { it.isNotBlank() }
                    ?: uri.lastPathSegment.orEmpty()
                VrPlaybackSource.ContentUri(uriString, title)
            }
            else -> null
        }
    }

    private suspend fun materialiseContentLaunchUri() {
        val uriString = runCatching { launchInput.requireFileUriString() }.getOrNull() ?: return
        val uri = Uri.parse(uriString)
        if (launchInput.launchMode == VrLaunchMode.FILE_URI && uri.scheme == "content") {
            resolvedContentDisplayName = launchInput.displayTitle?.takeIf { it.isNotBlank() }
                ?: queryContentDisplayName(uri)
        }
    }

    private suspend fun queryContentDisplayName(uri: Uri): String? = withContext(ioDispatcher) {
        runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) cursor.getString(idx)?.takeIf { it.isNotBlank() } else null
                } else {
                    null
                }
            }
        }.getOrNull()
    }

    private fun scanMediaFiles(): List<PlaylistItem> {
        val pictureDir = File("/sdcard/Pictures/FastMediaSorterVrTest")
        val movieDir = File("/sdcard/Movies/FastMediaSorterVrTest")

        // S1233: the scan keeps deriving the type from the filename - a filesystem walk of the test
        // folder has no typed source to carry, unlike a launch coming from the player.
        val playlist = VR_TEST_MEDIA_ORDER.mapNotNull { filename ->
            val isVideo = isVideoFilename(filename)
            val dir = if (isVideo) movieDir else pictureDir
            File(dir, filename).takeIf { file -> file.isFile }?.let { file ->
                PlaylistItem(
                    VrPlaybackSource.LocalFile(file),
                    if (isVideo) VrMediaType.VIDEO else VrMediaType.IMAGE,
                )
            }
        }

        val names = playlist.joinToString { it.source.displayName }
        Timber.d("DiagnosticXrActivity: VR test playlist contains ${playlist.size} files: $names")
        return playlist
    }

    private fun isVideoFilename(filename: String): Boolean {
        val extension = filename.substringAfterLast('.', missingDelimiterValue = "").lowercase()
        return extension in VIDEO_EXTENSIONS
    }

    /** S0964: true when this launch shows the interactive panel HUD instead of the banner. */
    private fun isPanelHudMode(): Boolean = launchInput.launchMode == VrLaunchMode.FILE_URI

    /**
     * S1218 (ADR-2): the live form of the HUD, decided in one place from the source rather than by
     * scattered visibility calls. A live channel has no duration, no position and no neighbour, so
     * the seek band and PREV/NEXT are not painted - and the controller stops resolving their
     * bindings, because a control that is hidden but still answers is the defect S1278 recorded.
     */
    private fun applyLiveMode(source: VrPlaybackSource) {
        val live = source.isLive
        hudRenderer.transportNavVisible = !live
        if (live) hudRenderer.seekRowVisible = false
        if (::playbackController.isInitialized) playbackController.liveMode = live
    }

    /**
     * S1223: the legend lists what S1232 and S1240 actually wired, in the order a newcomer meets
     * them. The menu-button settings row from S1240's table is deliberately absent - it belongs to
     * S1271 and is not in this build, and a legend row for an unwired binding is worse than none.
     */
    private fun buildLegendRows(): List<HudLegendRenderer.LegendRow> = listOf(
        row(R.string.vr_legend_input_trigger, R.string.vr_legend_action_click),
        row(R.string.vr_legend_input_trigger_hidden, R.string.vr_legend_action_summon),
        row(R.string.vr_legend_input_stick_x, R.string.vr_legend_action_seek),
        row(R.string.vr_legend_input_grip_stick_x, R.string.vr_legend_action_file_step),
        row(R.string.vr_legend_input_stick_y, R.string.vr_legend_action_zoom),
        row(R.string.vr_legend_input_grip, R.string.vr_legend_action_move_panel),
        // S1271 (goal 5): the settings panel must be named here, or the menu binding is a new
        // undiscoverable surface.
        row(R.string.vr_legend_input_menu, R.string.vr_legend_action_settings),
        row(R.string.vr_legend_input_ax, R.string.vr_legend_action_exit),
        row(R.string.vr_legend_input_panel_buttons, R.string.vr_legend_action_panel_buttons),
    )

    private fun row(inputRes: Int, actionRes: Int) =
        HudLegendRenderer.LegendRow(getString(inputRes), getString(actionRes))

    /**
     * S1223: the single restore point after the legend hands the HUD channel back. The repaint runs
     * directly rather than through [scheduleHudPanelRepaint] because the debounce would leave the
     * legend's texture stretched across the strip-sized quad for the length of the window.
     */
    /**
     * S1223: the seek tick stands down for the length of the legend. The bar cannot be seen while
     * the legend owns the channel, so a tick would only queue work that [renderPanelHud] drops.
     */
    private fun showLegend() {
        seekTicker.stop()
        // S1281: the legend owns the HUD channel, so the strip is not the surface the user is
        // ignoring - a countdown running under it would hide a strip that was never on screen.
        hudAutoHide.cancel()
        legendController?.show()
    }

    private fun restoreStripAfterLegend() {
        applyStripQuadGeometry()
        hudVisible = true
        renderPanelHud()
        refreshSeekPosition()
        seekTicker.start()
        armHudAutoHide()
    }

    /**
     * S1281: the single hide path. The HIDE button and the idle countdown must land in exactly the
     * same state, because a second flavour of hidden would need a second way back and S1232 shipped
     * only one - the controller summon.
     */
    private fun hideHudStrip() {
        if (isFinishing || isDestroyed) return
        hudAutoHide.cancel()
        // S1232: the quad stops drawing and stops reacting natively. Nothing is repainted - there
        // is no pill to leave behind, and the trigger is what brings it back.
        runtime.setHudVisible(false)
        // S1239: an invisible strip has no bar to advance; repainting it would be pure cost.
        hudVisible = false
        seekTicker.stop()
    }

    /**
     * S1281: armed only where the strip is genuinely on screen and owns the HUD channel - the
     * banner modes have no strip to hide, and a hidden one must not re-arm itself.
     */
    private fun armHudAutoHide() {
        if (!isPanelHudMode() || !hudVisible) return
        hudAutoHide.arm()
    }

    /**
     * S1271: the single restore point after the settings panel hands the HUD channel back - the
     * mirror of [restoreStripAfterLegend]. Both go through [applyStripQuadGeometry], so the size
     * setting survives every ownership round-trip and no path can leave the strip at panel
     * geometry.
     */
    private fun restoreStripAfterSettings() {
        applyStripQuadGeometry()
        hudVisible = true
        renderPanelHud()
        refreshSeekPosition()
        seekTicker.start()
        armHudAutoHide()
    }

    /** S1271: strip quad geometry with the session's size setting applied. */
    private fun applyStripQuadGeometry() {
        runtime.setHudQuadSize(
            PANEL_QUAD_WIDTH_M * stripQuadScale,
            PANEL_QUAD_HEIGHT_M * stripQuadScale,
            PANEL_QUAD_OFFSET_Y_M
        )
    }

    /**
     * S1271: the left menu button. The panel is modal over the strip on the one HUD channel; the
     * seek tick stands down like it does for the legend, and dismissal restores through
     * [restoreStripAfterSettings] only.
     */
    private fun toggleSettingsPanel() {
        val controller = settingsController ?: return
        if (controller.dismiss()) return
        seekTicker.stop()
        // S1281: same reason as the legend - the panel is modal over the strip, so the countdown
        // stands down until [restoreStripAfterSettings] re-arms it.
        hudAutoHide.cancel()
        refreshSettingsPanelModel()
        controller.show()
    }

    /** S1271: pull current override/track state into the panel model before painting. */
    private fun refreshSettingsPanelModel() {
        val autoLabel = getString(R.string.vr_settings_value_auto)
        settingsRenderer.layoutValue = layoutOverride?.let(::layoutLabel) ?: autoLabel
        settingsRenderer.projectionValue = projectionOverride?.let(::projectionLabel) ?: autoLabel
        settingsRenderer.subtitlesValue =
            if (::trackController.isInitialized) {
                trackController.subtitleLabel(hudSubsOffLabel, hudNoTracksLabel)
            } else {
                hudNoTracksLabel
            }
        settingsRenderer.resumeValue = getString(
            if (resumeFromLastPosition) R.string.vr_settings_value_on else R.string.vr_settings_value_off
        )
        settingsRenderer.distanceValue =
            (hudQuadDistanceM - HUD_QUAD_MIN_DISTANCE_M) / (HUD_QUAD_MAX_DISTANCE_M - HUD_QUAD_MIN_DISTANCE_M)
        settingsRenderer.sizeValue =
            (stripQuadScale - STRIP_SCALE_MIN) / (STRIP_SCALE_MAX - STRIP_SCALE_MIN)
    }

    private fun layoutLabel(layout: StereoLayout): String = when (layout) {
        StereoLayout.MONO -> getString(R.string.vr_settings_value_mono)
        StereoLayout.SIDE_BY_SIDE -> getString(R.string.vr_settings_value_sbs)
        StereoLayout.TOP_BOTTOM -> getString(R.string.vr_settings_value_over_under)
    }

    private fun projectionLabel(projection: ProjectionType): String = when (projection) {
        ProjectionType.FLAT -> getString(R.string.vr_settings_value_flat)
        // Degree values are locale-neutral numerals, deliberately not string resources.
        ProjectionType.HEMISPHERE_180 -> "180°"
        ProjectionType.SPHERE_360 -> "360°"
    }

    /**
     * S1271 (04.1): one funnel for every render-config application. The session override, when
     * set, wins over the per-file detection; clearing it (Auto) re-applies the last detected
     * config. Detection itself stays with [VrStereoConfigResolver] - the override never replaces
     * the default, it shadows it for the session.
     */
    private fun applyRenderConfig(config: RenderConfig) {
        lastAutoConfig = config
        runtime.setRenderConfig(
            (projectionOverride ?: config.projection).value,
            (layoutOverride ?: config.layout).value
        )
    }

    private fun reapplyRenderConfig() {
        lastAutoConfig?.let { applyRenderConfig(it) }
    }

    private fun buildSettingsListener() = object : HudSettingsInteractionDispatcher.SettingsListener {
        override fun onLayoutCycle(step: Int) {
            hapticBridge.triggerClickFeedback()
            layoutOverride = cycleRing(LAYOUT_RING, layoutOverride, step)
            reapplyRenderConfig()
            refreshSettingsPanelModel()
            settingsController?.requestRepaint()
        }

        override fun onProjectionCycle(step: Int) {
            hapticBridge.triggerClickFeedback()
            projectionOverride = cycleRing(PROJECTION_RING, projectionOverride, step)
            reapplyRenderConfig()
            refreshSettingsPanelModel()
            settingsController?.requestRepaint()
        }

        override fun onDistanceChanged(value: Float) {
            hudQuadDistanceM =
                HUD_QUAD_MIN_DISTANCE_M + value * (HUD_QUAD_MAX_DISTANCE_M - HUD_QUAD_MIN_DISTANCE_M)
            // Applies to the quad the panel itself sits on - the user sees the distance move live.
            runtime.setHudQuadDistance(hudQuadDistanceM)
            settingsController?.requestRepaint()
        }

        override fun onSizeChanged(value: Float) {
            stripQuadScale = STRIP_SCALE_MIN + value * (STRIP_SCALE_MAX - STRIP_SCALE_MIN)
            // Live feedback on the panel's own quad; the strip takes the same scale at the
            // restore point (applyStripQuadGeometry).
            runtime.setHudQuadSize(
                HudSettingsController.QUAD_WIDTH_M * stripQuadScale,
                HudSettingsController.QUAD_HEIGHT_M * stripQuadScale,
                HudSettingsController.QUAD_OFFSET_Y_M
            )
            settingsController?.requestRepaint()
        }

        override fun onSubtitlesCycle(step: Int) {
            hapticBridge.triggerClickFeedback()
            if (!::trackController.isInitialized) return
            trackController.cycleSubtitle(step) {
                refreshTrackRowsAndRepaint()
                refreshSettingsPanelModel()
                settingsController?.requestRepaint()
            }
        }

        override fun onResumeCycle(step: Int) {
            hapticBridge.triggerClickFeedback()
            resumeFromLastPosition = !resumeFromLastPosition
            refreshSettingsPanelModel()
            settingsController?.requestRepaint()
        }

        override fun onHoverStateChanged(isHovered: Boolean) {
            hapticBridge.triggerHoverFeedback()
            settingsController?.requestRepaint()
        }
    }

    /** S1271: cycle a nullable ring (null = Auto) by [step]. */
    private fun <T> cycleRing(ring: List<T?>, current: T?, step: Int): T? =
        ring[(ring.indexOf(current) + step).mod(ring.size)]

    /**
     * S0964: paint the interactive panel (nav, volume, depth, track rows) into the HUD quad.
     * Called on state changes only - never per frame (S0290). Main thread.
     */
    private fun renderPanelHud() {
        // S1223: the legend borrows this same texture channel. Uploading the strip while it is up
        // would stretch a 2560x360 texture across the legend's quad - one guard at the only queueHud
        // call site covers every repaint trigger (ticker, track change, slider drag) at once.
        val isFinishingOrDestroyed = isFinishing || isDestroyed
        val isOverlayVisible = legendController?.isVisible == true || settingsController?.isVisible == true
        if (isFinishingOrDestroyed || isOverlayVisible) {
            return
        }
        val bitmap = hudBitmap
        val canvas = hudCanvas
        if (bitmap == null || canvas == null) return
        hudRenderer.render(canvas)
        val buf = getReusablePanelHudBuffer()
        bitmap.copyPixelsToBuffer(buf)
        buf.rewind()
        val bytes = reusablePanelHudBytes?.takeIf { it.size == buf.remaining() }
            ?: ByteArray(buf.remaining()).also { reusablePanelHudBytes = it }
        buf.get(bytes)
        runtime.queueHud(bytes, HudCanvasRenderer.WIDTH, HudCanvasRenderer.HEIGHT)
    }

    /** S0964: pull current track labels/availability from the player into the panel model. */
    private fun refreshTrackRows() {
        hudRenderer.audioTrackLabel = trackController.audioLabel(hudNoTracksLabel)
        hudRenderer.subtitleTrackLabel = trackController.subtitleLabel(hudSubsOffLabel, hudNoTracksLabel)
        hudRenderer.audioRowEnabled = trackController.hasMultipleAudioTracks()
        hudRenderer.subsRowEnabled = trackController.hasSubtitleTracks()
    }

    private fun refreshTrackRowsAndRepaint() {
        refreshTrackRows()
        scheduleHudPanelRepaint()
    }

    /**
     * S1239: pull the player's position into the seek band and repaint. Main thread - the ticker
     * posts on the same handler the debounced repaint uses.
     *
     * A null position hides the band rather than freezing it: that is an image, or a source whose
     * duration is unset, and a handle nailed to zero would invite a drag that cannot go anywhere.
     */
    private fun refreshSeekPosition() {
        val position = playbackController.positionOrNull()
        val visible = position != null
        val label = position?.let { seekTimeLabel(it.positionMs, it.durationMs) }.orEmpty()
        // Repaint only when something a viewer could see moved. The label has one-second
        // granularity, so this also spares a live source - whose duration never resolves - a
        // 3.7 MB texture upload every second for a band that stays hidden.
        if (visible == hudRenderer.seekRowVisible && label == hudRenderer.timeLabel) return
        hudRenderer.seekRowVisible = visible
        hudRenderer.timeLabel = label
        hudRenderer.seekProgress =
            position?.let { it.positionMs.toFloat() / it.durationMs.toFloat() } ?: 0f
        scheduleHudPanelRepaint()
    }

    /**
     * S1239: `DateUtils` already renders M:SS and H:MM:SS, so the immersive HUD does not become the
     * seventh place in this project carrying its own duration formatter.
     */
    private fun seekTimeLabel(positionMs: Long, durationMs: Long): String {
        val elapsed = DateUtils.formatElapsedTime(TimeUnit.MILLISECONDS.toSeconds(positionMs))
        val total = DateUtils.formatElapsedTime(TimeUnit.MILLISECONDS.toSeconds(durationMs))
        return "$elapsed / $total"
    }

    /** S0964: debounced panel repaint; no-op on the banner (diagnostic) path. */
    private fun scheduleHudPanelRepaint() {
        if (!isPanelHudMode() || hudRepaintScheduled) return
        hudRepaintScheduled = true
        hudRepaintHandler.postDelayed({
            hudRepaintScheduled = false
            renderPanelHud()
        }, HUD_REPAINT_DEBOUNCE_MS)
    }

    private suspend fun decodeBundledAsset(): Boolean {
        applyRenderConfig(RenderConfig(ProjectionType.SPHERE_360, StereoLayout.MONO))
        hudRenderer.depthRowVisible = false
        hudRenderer.currentFilename = "vr_diagnostic_360_mono.jpg (bundled)"
        if (isPanelHudMode()) {
            renderPanelHud()
        } else {
            hudBanner.queueFilename(
                "vr_diagnostic_360_mono.jpg (bundled)",
                ProjectionType.SPHERE_360,
                StereoLayout.MONO
            )
        }

        // S0382 Phase 04 / ADR-1: decode and the large RGBA copy run on Dispatchers.IO (VrTextureDecoder)
        // so the focus transition is never blocked on the main thread.
        val decoded = textureDecoder.decodeBundled() ?: return false
        textureBytes = decoded.bytes
        textureWidth = decoded.width
        textureHeight = decoded.height
        return true
    }

    private suspend fun decodeImageToActivityBytes(source: VrPlaybackSource): Boolean {
        val displayName = source.displayName
        val config = stereoConfigResolver.resolve(displayName)
        applyRenderConfig(config)
        hudRenderer.depthRowVisible = config.layout != StereoLayout.MONO
        hudRenderer.currentFilename = displayName
        if (isPanelHudMode()) {
            renderPanelHud()
        } else {
            hudBanner.queueFilename(displayName, config.projection, config.layout)
        }

        // S0382 Phase 04 / ADR-1: decode + RGBA copy off the main thread (VrTextureDecoder).
        val decoded = when (source) {
            is VrPlaybackSource.LocalFile -> textureDecoder.decodeFile(source.file)
            is VrPlaybackSource.ContentUri -> textureDecoder.decodeUri(Uri.parse(source.uri), displayName)
            is VrPlaybackSource.NetworkStream -> null
        } ?: return false
        textureBytes = decoded.bytes
        textureWidth = decoded.width
        textureHeight = decoded.height
        return true
    }

    private fun navigateToNextMedia() {
        if (mediaPlaylist.isEmpty()) return
        currentPlaylistIndex = (currentPlaylistIndex + 1) % mediaPlaylist.size
        loadCurrentMediaItem()
    }

    private fun navigateToPrevMedia() {
        if (mediaPlaylist.isEmpty()) return
        currentPlaylistIndex = if (currentPlaylistIndex - 1 < 0) {
            mediaPlaylist.size - 1
        } else {
            currentPlaylistIndex - 1
        }
        loadCurrentMediaItem()
    }

    /**
     * S1217: a VR file downloaded from a site keeps its descriptive name and loses the layout token,
     * so the filename scan calls it flat and mono and the film plays that way for its whole run. The
     * container often still carries `st3d`/`sv3d` boxes. Read them off the main thread and correct
     * the render config; arriving a beat late is plainly better than never arriving.
     *
     * Deliberately one-directional - it only ever turns MONO into stereo. A metadata verdict that
     * says mono is not allowed to overrule a filename that said 360 or SBS, because the diagnostic
     * test media is named correctly and would regress on files whose boxes are less complete than
     * their names.
     */
    private fun correctStereoFromMetadata(file: File, current: RenderConfig) {
        if (current.layout != StereoLayout.MONO) return
        stereoMetadataJob = lifecycleScope.launch(Dispatchers.IO) {
            val fromBoxes = stereoConfigResolver.resolveFromMetadata(file.absolutePath)
            if (fromBoxes == null || fromBoxes.layout == StereoLayout.MONO) return@launch
            withContext(Dispatchers.Main) { applyStereoFromMetadata(fromBoxes, file) }
        }
    }

    private fun isCurrentLocalFile(file: File): Boolean {
        val source = mediaPlaylist.getOrNull(currentPlaylistIndex)?.source
        return source is VrPlaybackSource.LocalFile && source.file == file
    }

    private fun applyStereoFromMetadata(config: RenderConfig, file: File) {
        if (isFinishing || isDestroyed || !isCurrentLocalFile(file)) return
        val filename = file.name
        Timber.d(
            "VrStereo: container metadata corrected layout to %s projection=%s file=%s",
            config.layout,
            config.projection,
            filename,
        )
        applyRenderConfig(config)
        hudRenderer.depthRowVisible = true
        if (isPanelHudMode()) scheduleHudPanelRepaint()
    }

    private fun loadCurrentMediaItem() {
        val item = mediaPlaylist[currentPlaylistIndex]
        val source = item.source
        val name = source.displayName
        Timber.d("Loading media item at index $currentPlaylistIndex: $name")

        pausedBySessionFocusLoss = false
        hudRenderer.currentFilename = name
        imageLoadJob?.cancel()
        stereoMetadataJob?.cancel()
        playbackCtrl.release()

        val config = stereoConfigResolver.resolve(name)
        applyRenderConfig(config)
        hudRenderer.depthRowVisible = config.layout != StereoLayout.MONO
        applyLiveMode(source)
        if (isPanelHudMode()) {
            refreshTrackRowsAndRepaint()
        } else {
            hudBanner.queueFilename(name, config.projection, config.layout)
        }
        if (item.mediaType == VrMediaType.VIDEO && source is VrPlaybackSource.LocalFile) {
            // A live source has no container to read side-by-side metadata out of before playing.
            correctStereoFromMetadata(source.file, config)
        }

        // S1233: the carried type decides, not the extension - see the PlaylistItem note.
        if (isDecodableImageItem(item)) {
            runtime.setVideoSurfaceEnabled(false)
            // S0290 Phase 11: decode off-main via the Glide pool (VrTextureDecoder). queueFrame stays on
            // Dispatchers.IO - it copies into the native pendingFrameData vector; the decoder returns the
            // bitmap to the pool internally so the main thread sees no GC pause per slide change.
            // S0960 graceful path: a null decode keeps the previous slide instead of crashing.
            imageLoadJob = lifecycleScope.launch(Dispatchers.IO) {
                val decoded = when (source) {
                    is VrPlaybackSource.LocalFile -> textureDecoder.decodeFile(source.file)
                    is VrPlaybackSource.ContentUri -> textureDecoder.decodeUri(Uri.parse(source.uri), name)
                    is VrPlaybackSource.NetworkStream -> null
                }
                ensureActive()
                if (decoded != null) {
                    runtime.queueFrame(decoded.bytes, decoded.width, decoded.height)
                    Timber.d("Loaded and queued image: $name at ${decoded.width}x${decoded.height}")
                } else {
                    // S1221: the banner, the resolved layout and the playlist index have all already
                    // advanced to this file, so simply returning left the PREVIOUS slide on the quad
                    // wearing the new file's label. That is what got reported as broken stereo
                    // detection and cost a session's diagnosis. The banner must never describe a
                    // frame that is not there.
                    Timber.w("Failed to decode image $name; surfacing the failure")
                    if (isPanelHudMode()) {
                        withContext(Dispatchers.Main) {
                            hudRenderer.currentFilename = "$DECODE_FAILED_LABEL $name"
                            refreshTrackRowsAndRepaint()
                        }
                    } else {
                        hudBanner.queueError(name, DECODE_FAILED_LABEL)
                    }
                }
            }
        } else {
            if (sessionReady) {
                if (!playbackCtrl.start(source)) {
                    hudBanner.queueError(name, "Playback Start Failed")
                }
            } else {
                Timber.d("DiagnosticXrActivity: deferring video playback until native session is ready")
            }
        }
    }

    @Keep
    fun onNativeInputEvent(eventType: Int) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            // S1223: the press that closes the legend does nothing else. A deflection that both
            // dismissed and seeked would teach the user that the binding they just read about does
            // something unrelated to what it said.
            if (legendController?.dismiss() == true) return@runOnUiThread
            if (eventType == INPUT_EVENT_BACK) {
                if (settingsController?.isVisible == true) {
                    toggleSettingsPanel()
                } else {
                    renderThread?.requestExit()
                }
                return@runOnUiThread
            }
            // S1271: the menu button is a pure toggle - open the settings panel, or close it and
            // restore the strip. Checked before every media-gated branch for the same reason as
            // summon below: the panel must stay reachable with an empty playlist.
            if (eventType == INPUT_EVENT_MENU_TOGGLE) {
                toggleSettingsPanel()
                return@runOnUiThread
            }
            // S1232: summon is checked before the playlist guard below. Bringing the panel back is
            // valid with an empty playlist - navigation is not - and gating it on media would make
            // a hidden HUD unrecoverable in exactly the state where the user needs to reach exit.
            if (eventType == INPUT_EVENT_HUD_SUMMON) {
                runtime.setHudVisible(true)
                hudVisible = true
                // S1239: the bar is stale by however long the strip was hidden - refresh before
                // resuming the tick so the handle is never seen in its pre-hide position.
                refreshSeekPosition()
                seekTicker.start()
                // S1281: a summoned strip starts its own countdown, so the summon that was meant
                // to reach one control does not leave the strip standing for the rest of the film.
                armHudAutoHide()
                return@runOnUiThread
            }
            // S1240: seeking is about the item already playing, so it is not gated on the playlist
            // the way stepping between files is.
            when (eventType) {
                INPUT_EVENT_SEEK_FORWARD -> {
                    playbackController.seekBy(SEEK_STEP_MS)
                    return@runOnUiThread
                }
                INPUT_EVENT_SEEK_BACK -> {
                    playbackController.seekBy(-SEEK_STEP_MS)
                    return@runOnUiThread
                }
            }
            if (mediaPlaylist.isEmpty()) return@runOnUiThread
            when (eventType) {
                INPUT_EVENT_NEXT -> navigateToNextMedia()
                INPUT_EVENT_PREV -> navigateToPrevMedia()
            }
        }
    }

    @Keep
    fun onNativeRayInteraction(uvX: Float, uvY: Float, isHover: Boolean, isClick: Boolean) {
        // S0290 (owner round 3 - HUD bug fix 2026-05-22 16:30): the previous implementation
        // re-rendered the full HudCanvasRenderer panel here on every native-driven ray-tick
        // (~12 ms cadence) and pushed `hudRgbaBytes` to native via
        // `runtime.queueHud(hudRgbaBytes, 1024, 512)`. Two problems with that path:
        //   1. ByteBuffer.wrap(ByteArray) + Bitmap.copyPixelsToBuffer does not reliably fill
        //      a heap-backed buffer on Android - the resulting hudRgbaBytes stayed all-zero,
        //      which was visible in logcat as `xr_session_queue_hud STORED 1024x512 first
        //      pixel RGBA=0,0,0,0` every frame.
        //   2. Even if the buffer wrote correctly, blasting the HUD texture every frame
        //      OVERWROTE the filename banner queued by queueFilenameHud on slide change,
        //      so the user never saw the banner content (transparent zeros texture).
        // The hover dispatch stays so panel buttons keep getting click events. The HUD
        // visual is now owned solely by queueFilenameHud, which runs on slide load and on
        // session resume.
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            // S1223: only a real press closes the legend. Dismissing on hover would take it away
            // the moment the ray crossed it, which is before anyone has read it.
            if (isClick && legendController?.dismiss() == true) return@runOnUiThread
            // S1271: exactly one dispatcher is consulted - the one belonging to the current quad
            // owner. The strip's hidden rectangles must never receive a settings-panel ray click.
            if (settingsController?.isVisible == true) {
                settingsDispatcher.dispatch(uvX, uvY, isHover, isClick)
                return@runOnUiThread
            }
            // S1281: the ray is on the strip, so the user is still using it - push the deadline
            // back. poke() is a no-op unless the countdown is armed, so the hidden and modal cases
            // need no guard here.
            hudAutoHide.poke()
            interactionDispatcher.dispatch(uvX, uvY, isHover, isClick)
        }
    }

    @Keep
    fun onNativeSessionFocusChanged(focused: Boolean) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            Timber.d("FMSAND-5595: diagnostic focus=%b paused=%b", focused, pausedBySessionFocusLoss)
            if (!focused) {
                pausePlaybackOnFocusLoss()
            } else if (pausedBySessionFocusLoss) {
                resumePlaybackOnFocusGain()
            }
        }
    }

    private fun pausePlaybackOnFocusLoss() {
        val player = playbackCtrl.player ?: return
        if (!player.isPlaying) return
        pausedBySessionFocusLoss = true
        if (::playbackController.isInitialized) {
            playbackController.pause()
        } else {
            player.pause()
        }
        hudRenderer.isPlaying = false
        if (isPanelHudMode()) scheduleHudPanelRepaint()
    }

    private fun resumePlaybackOnFocusGain() {
        pausedBySessionFocusLoss = false
        val player = playbackCtrl.player ?: return
        if (::playbackController.isInitialized) {
            playbackController.play()
        } else {
            player.play()
        }
        hudRenderer.isPlaying = true
        if (isPanelHudMode()) scheduleHudPanelRepaint()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // Signal the render thread that HzOS has registered the volumetric window so
        // nativeStartSession will see "Activity is already in the ready state" instead of
        // deferring. CompletableDeferred.complete() is idempotent after the first call.
        if (hasFocus) windowFocusedDeferred.complete(Unit)
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        maybeStartRenderThread("surfaceCreated")
    }

    override fun onResume() {
        super.onResume()
        if (::surfaceView.isInitialized && surfaceView.holder.surface.isValid) {
            maybeStartRenderThread("onResume")
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
    }

    private fun maybeStartRenderThread(reason: String) {
        if (renderThread != null || !::surfaceView.isInitialized) return
        // S0382 Phase 04: the render thread receives the texture buffer by value at construction,
        // so it must not start until the off-main-thread initial decode has populated it. The
        // decode-completion callback re-invokes this method once the buffer is ready.
        if (!initialDecodeComplete) return
        val surface = surfaceView.holder.surface
        if (!surface.isValid) {
            return
        }
        renderThread = DiagnosticXrRenderThread(
            activity = this,
            surface = surface,
            runtime = runtime,
            textureBytes = textureBytes,
            textureWidth = textureWidth,
            textureHeight = textureHeight,
            windowFocused = windowFocusedDeferred,
            onSessionReady = ::onRenderThreadSessionReady,
            onExitDelivered = ::onRenderThreadExit,
            onStartFailed = ::onRenderThreadStartFailed,
        ).also {
            it.start()
            exitHandler.markFirstFramePresented(SystemClock.elapsedRealtime())
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        Timber.d("surfaceDestroyed; requesting exit")
        renderThread?.requestExit()
    }

    override fun onPause() {
        super.onPause()
        pausedBySessionFocusLoss = false
        // S1281: no Handler message may outlive the session - its expiry would call into a runtime
        // that shutdownRenderThreadSync has already torn down.
        hudAutoHide.cancel()
        // S0290 Phase 09 + owner round 3 (2026-05-22): order matters. Release ExoPlayer FIRST so it lets go of the Surface it received from runtime.getVideoSurface(); only then tear down the native side which destroys the underlying SurfaceTexture / GL texture. The reverse order caused VideoFrameReleaseHelper to call Surface.setFrameRate on an already-released Surface (logcat: "Surface has already been released") and MediaCodec.flush on a Released codec at every immersive exit.
        // S1239: stop the tick before the player goes away, so no repaint outlives it.
        seekTicker.stop()
        playbackCtrl.release()
        shutdownRenderThreadSync(PAUSE_SHUTDOWN_TIMEOUT_MS)
    }

    override fun onDestroy() {
        // onPause normally already tore everything down (Phase 09); this is the belt-and-braces path for the rare process-death-after-pause case where onPause did not get to finish. Same ordering rule: ExoPlayer release before native shutdown.
        hudAutoHide.cancel()
        seekTicker.stop()
        playbackCtrl.release()
        shutdownRenderThreadSync(SHUTDOWN_TIMEOUT_MS)
        hudRepaintHandler.removeCallbacksAndMessages(null)
        subtitleController?.release()
        subtitleController = null
        textureDecoder.releaseBuffer()
        hudBanner.releaseBuffers()
        legendController?.release()
        legendController = null
        // S1271: free the panel's buffers and reset the natively-persisted quad distance - the
        // five controls are session-scoped, and the distance override outlives the session in
        // native state unless it is put back.
        settingsController?.release()
        settingsController = null
        runtime.setHudQuadDistance(HUD_QUAD_DEFAULT_DISTANCE_M)
        reusablePanelHudBuffer = null
        reusablePanelHudBytes = null
        // S1640: unsubscribe at the terminal boundary, never in surfaceDestroyed - the surface is
        // recreated while the activity lives, and removing there would leave it without callbacks.
        if (::surfaceView.isInitialized) {
            surfaceView.holder.removeCallback(this)
        }
        super.onDestroy()
    }

    /** S0290 Phase 09: synchronously request exit, wait up to [timeoutMs] for the render thread to finish, and null the reference so the next [surfaceCreated] starts a fresh thread. */
    private fun shutdownRenderThreadSync(timeoutMs: Long) {
        val thread = renderThread ?: return
        thread.requestExit()
        thread.join(timeoutMs)
        if (thread.isAlive) {
            // Wedged native runFrameLoop: no safe synchronous kill (no Thread.stop). Abandoning it
            // retains this Activity plus the live native EGL/OpenXR session until it unwedges.
            Timber.e(
                "DiagnosticXrActivity: render thread did not exit within ${timeoutMs}ms; " +
                    "abandoning it still-alive - leaks Activity + native XR session"
            )
        }
        renderThread = null
        sessionReady = false
        // Re-arm the window-focus gate so the next render-thread start awaits a fresh window-focus
        // signal instead of the completed one from the session we just tore down (re-entry gate).
        windowFocusedDeferred = CompletableDeferred()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (exitHandler.onKeyEvent(event, SystemClock.elapsedRealtime())) return true
        return super.onKeyDown(keyCode, event)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (exitHandler.onMotionEvent(event, SystemClock.elapsedRealtime())) return true
        return super.onTouchEvent(event)
    }

    private fun onRenderThreadExit() {
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                // S0295 Phase 02 step 02.4: render-thread exit from an OpenXR session that ran to its end (user dismissed via input handler after viewing) is the natural "completed" path. CancelledByUser remains the result for the explicit back-press shortcut in onBackPressedDispatcher above.
                Timber.d("render thread done; returning to panel target")
                returnDispatcher.deliverReturnAndFinish(VrLaunchResult.CompletedNormally)
            }
        }
    }

    private fun onRenderThreadSessionReady() {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            // S0382 Phase 04: immersive session is ready and the first frame renders now -
            // remove the 2D loading indicator.
            dismissInitialLoadingOverlay()
            sessionReady = true
            if (mediaPlaylist.isEmpty() || currentPlaylistIndex !in mediaPlaylist.indices) return@runOnUiThread
            val item = mediaPlaylist[currentPlaylistIndex]
            val source = item.source
            val name = source.displayName
            val config = stereoConfigResolver.resolve(name)
            // A native session that has just become ready owns a freshly created 1x1 placeholder
            // HUD texture, and the prior session's shutdown cleared any pending HUD bytes. Re-queue
            // the current item's filename banner here for EVERY media type so a fresh session always
            // repaints the banner instead of leaving the placeholder. Video already did this; image
            // items previously relied solely on the one-time onCreate decode path, which is not
            // re-run when a session is recreated, leaving the placeholder visible on re-entry.
            applyRenderConfig(config)
            hudRenderer.depthRowVisible = config.layout != StereoLayout.MONO
            hudRenderer.currentFilename = name
            applyLiveMode(source)
            // S0964: the quad-size override persists in native state across sessions within one
            // process, so EVERY mode must (re)assert its own size here - a diagnostic launch after
            // a VR Cinema one would otherwise stretch the banner onto the panel-sized quad.
            if (isPanelHudMode()) {
                applyStripQuadGeometry()
            } else {
                runtime.setHudQuadSize(BANNER_QUAD_WIDTH_M, BANNER_QUAD_HEIGHT_M, BANNER_QUAD_OFFSET_Y_M)
                hudBanner.queueFilename(name, config.projection, config.layout)
            }
            // S1233: was isVideoFilename, which knows only mp4/mkv - a .webm or .mov item silently
            // never restarted when a recreated session became ready.
            if (item.mediaType == VrMediaType.VIDEO) {
                if (!playbackCtrl.start(source)) {
                    hudBanner.queueError(name, "Playback Start Failed")
                }
            }
            if (isPanelHudMode()) {
                // After playbackCtrl.start so the panel model already reflects snapshot state;
                // track rows populate later via onTracksChanged.
                refreshTrackRows()
                renderPanelHud()
                // S1281: the strip is on screen from session entry, so its countdown starts here
                // rather than only after a restore. A first-entry legend cancels it and
                // [restoreStripAfterLegend] arms it again.
                armHudAutoHide()
                maybeShowLegendOnFirstEntry()
            }
        }
    }

    /**
     * S1223: shown once per install. The flag is written after the legend is on screen rather than
     * before, so a process death between the two does not silently burn the single showing.
     */
    private fun maybeShowLegendOnFirstEntry() {
        lifecycleScope.launch {
            if (legendPreferences.isShown()) return@launch
            showLegend()
            legendPreferences.markShown()
        }
    }

    private fun onRenderThreadStartFailed(result: DiagnosticXrNativeResult) {
        Timber.w("render thread start failed: $result")
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                returnDispatcher.deliverReturnAndFinish(VrLaunchResult.Crashed("native_start_failed:$result"))
            }
        }
    }

    private companion object {
        // Event codes raised by triggerJniInputCallback in xr_session.cpp - keep both sides in step.
        private const val INPUT_EVENT_NEXT = 1
        private const val INPUT_EVENT_PREV = 2
        private const val INPUT_EVENT_HUD_SUMMON = 3
        private const val INPUT_EVENT_SEEK_FORWARD = 4
        private const val INPUT_EVENT_SEEK_BACK = 5
        private const val INPUT_EVENT_MENU_TOGGLE = 6 // S1271: left menu button - settings panel
        private const val INPUT_EVENT_BACK = 11

        // S1271: settings-panel slider ranges. Distance mirrors the native clamp in
        // xr_hud_set_quad_distance; scale bounds keep the strip readable at either end.
        private const val HUD_QUAD_MIN_DISTANCE_M = 0.8f
        private const val HUD_QUAD_MAX_DISTANCE_M = 3.0f
        private const val HUD_QUAD_DEFAULT_DISTANCE_M = 1.5f
        private const val STRIP_SCALE_MIN = 0.6f
        private const val STRIP_SCALE_MAX = 1.6f

        // S1271: cycle rings for the override rows; null = Auto (per-file detection).
        private val LAYOUT_RING = listOf(
            null,
            StereoLayout.MONO,
            StereoLayout.SIDE_BY_SIDE,
            StereoLayout.TOP_BOTTOM,
        )
        private val PROJECTION_RING = listOf(
            null,
            ProjectionType.FLAT,
            ProjectionType.HEMISPHERE_180,
            ProjectionType.SPHERE_360,
        )

        // S1240: one thumbstick deflection = one 10 s step. The number is not invented - it is what
        // docs/VR_CONTROLS.md has documented as the intended seek granularity since before the
        // binding existed.
        private const val SEEK_STEP_MS = 10_000L

        private const val MEDIA_SETTINGS_TAB_INDEX = 1
        const val SHUTDOWN_TIMEOUT_MS = 3_000L

        // S0290 Phase 09: onPause runs on the main thread; keep the join wait shorter than the standard ANR window so re-entry is responsive while still giving the render thread time to release EGL/OpenXR resources.
        const val PAUSE_SHUTDOWN_TIMEOUT_MS = 2_000L
        private const val REQUEST_CODE_HAND_TRACKING = 1001

        // S1221: shown instead of leaving the previous slide on the quad under the new file's name.
        // English literal like the neighbouring "Playback Start Failed" - the immersive HUD is a
        // diagnostic surface and is not localized.
        private const val DECODE_FAILED_LABEL = "Decode Failed"

        // S0960: bytes per ARGB_8888 / RGBA pixel for buffer sizing (panel HUD copy buffer).
        private const val RGBA_BYTES_PER_PIXEL = 4

        // S0964: world-space HUD quad sizes per mode. Banner values mirror the native defaults
        // (S0291 owner decision). The panel quad matched the 1024x640 texture aspect until S1228
        // reshaped it - see below.
        private const val BANNER_QUAD_WIDTH_M = 0.3f
        private const val BANNER_QUAD_HEIGHT_M = 0.113f

        // S1228 (owner, in-headset 2026-07-27): 0.48x0.30 m block -> 1.40x0.197 m strip, matching
        // the 2560x360 canvas. The text was ~0.015 m tall at the 1.5 m watch distance and unreadable;
        // the wider quad puts it at ~0.028 m while the flatter shape stops covering the film.
        private const val PANEL_QUAD_WIDTH_M = 1.40f
        private const val PANEL_QUAD_HEIGHT_M = 0.197f

        // S1228: drop the strip below the gaze ray so it stops covering the film. It clears the
        // S0986 subtitle quad, which spans -0.5625..-0.4375 m: the strip spans -0.3985..-0.2015 m.
        private const val PANEL_QUAD_OFFSET_Y_M = -0.30f

        // The diagnostic banner keeps the S0290 round-3 centring - it is meant to land on the
        // owner's screenshots without a head tilt.
        private const val BANNER_QUAD_OFFSET_Y_M = 0.0f

        // S0964: coalesce repaint bursts (slider drags) into one queueHud per window.
        private const val HUD_REPAINT_DEBOUNCE_MS = 100L

        // S1233: a carried list shorter than this has nothing to navigate, so the host stays on its
        // single-file path rather than pretending one file is a playlist.
        private const val MIN_NAVIGABLE_PLAYLIST_SIZE = 2

        private val VIDEO_EXTENSIONS = setOf("mp4", "mkv")

        // S0290 (owner round 3 2026-05-22): full coverage matrix - 3 projections × 3 stereo layouts × {image, video} = 18 entries plus the original FLAT mono (moraine lake). Stereo variants ship with diagnostic L/R overlays (see setup_test_vr.ps1) so the viewer can verify per-eye routing by closing one eye in the headset.
        // Test matrix: 360°/180°/flat × mono/TB-stereo/SBS-stereo × image+video. L/R overlays in setup_test_vr.ps1.
        private val VR_TEST_MEDIA_ORDER = listOf(
            "diagnostic_360_mono.jpg", "diagnostic_360_stereo_tb.jpg", "diagnostic_360_stereo_sbs.jpg",
            "diagnostic_180_mono.jpg", "diagnostic_180_stereo_tb.jpg", "diagnostic_180_stereo_sbs.jpg",
            "moraine_lake_flat_mono.jpg", "moraine_lake_flat_tb.jpg", "moraine_lake_flat_sbs.jpg",
            "lakeside_flat_mono.jpg",
            "video_360_mono.mp4", "video_360_stereo_tb.mp4", "video_360_stereo_sbs.mp4",
            "video_180_mono.mp4", "video_180_stereo_tb.mp4", "video_180_stereo_sbs.mp4",
            "big_buck_bunny_flat_mono.mp4", "big_buck_bunny_flat_tb.mp4", "big_buck_bunny_flat_sbs.mp4",
        )
    }
}
