package com.sza.fastmediasorter.ui.xr

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.annotation.Keep
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.util.LocaleHelper
import com.sza.fastmediasorter.core.xr.VrLaunchMode
import com.sza.fastmediasorter.core.xr.VrLaunchPayloadHolder
import com.sza.fastmediasorter.core.xr.VrMediaType
import com.sza.fastmediasorter.core.xr.VrPanelReturnTarget
import com.sza.fastmediasorter.core.xr.runtime.DiagnosticXrNativeResult
import com.sza.fastmediasorter.core.xr.runtime.DiagnosticXrRuntime
import com.sza.fastmediasorter.ui.xr.browse.ImmersiveBrowseCell
import com.sza.fastmediasorter.ui.xr.browse.ImmersiveBrowseContentLoader
import com.sza.fastmediasorter.ui.xr.browse.ImmersiveBrowseGridRenderer
import com.sza.fastmediasorter.ui.xr.browse.ImmersiveBrowseInteractionDispatcher
import com.sza.fastmediasorter.ui.xr.browse.ImmersiveBrowsePlaybackController
import com.sza.fastmediasorter.ui.xr.browse.ImmersiveBrowsePlaybackHud
import com.sza.fastmediasorter.ui.xr.browse.ImmersiveThumbnailDecoder
import com.sza.fastmediasorter.ui.xr.helpers.HudHapticBridge
import dagger.Lazy
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import timber.log.Timber
import java.io.File
import java.nio.ByteBuffer
import javax.inject.Inject

/**
 * S0963 (Pillar 2): immersive file browser. Reads a resource through the domain layer, renders a
 * thumbnail grid on the HUD quad (the ray-addressable surface), and on selection transitions
 * in-process to playback on the main media quad - no OpenXR session re-launch per pick (S0773 §8).
 * Shares the render thread / native runtime / haptics with the diagnostic host without editing it.
 */
@AndroidEntryPoint
class ImmersiveBrowseActivity : ComponentActivity(), SurfaceHolder.Callback {
    // S2930: BaseActivity is generic over a ViewBinding, so the locale wrapper is applied directly here.
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.applyLocale(newBase))
    }

    @Inject lateinit var runtimeProvider: Lazy<DiagnosticXrRuntime>

    private val runtime: DiagnosticXrRuntime
        get() = runtimeProvider.get()

    @Inject lateinit var payloadHolder: VrLaunchPayloadHolder

    @Inject lateinit var contentLoader: ImmersiveBrowseContentLoader

    @Inject lateinit var thumbnailDecoder: ImmersiveThumbnailDecoder

    @Inject lateinit var playbackController: ImmersiveBrowsePlaybackController

    private enum class BrowseState { BROWSE, PLAYBACK }

    private var renderThread: DiagnosticXrRenderThread? = null
    private var surface: android.view.Surface? = null
    private lateinit var surfaceView: SurfaceView
    private var windowFocusedDeferred = CompletableDeferred<Unit>()
    private var renderThreadStarted = false

    private val gridRenderer = ImmersiveBrowseGridRenderer()
    private val playbackHud = ImmersiveBrowsePlaybackHud()
    private lateinit var dispatcher: ImmersiveBrowseInteractionDispatcher
    private lateinit var hapticBridge: HudHapticBridge
    private lateinit var hudBitmap: Bitmap
    private lateinit var hudCanvas: Canvas
    private lateinit var playbackHudBitmap: Bitmap
    private lateinit var playbackHudCanvas: Canvas
    private var reusableHudBuffer: ByteBuffer? = null
    private var reusableHudBytes: ByteArray? = null
    private var reusablePlaybackHudBuffer: ByteBuffer? = null
    private var reusablePlaybackHudBytes: ByteArray? = null
    private val hudAutoHideHandler = Handler(Looper.getMainLooper())
    private val hudHideRunnable = Runnable {
        if (state == BrowseState.PLAYBACK) {
            playbackHudVisible = false
            runtime.setHudVisible(false)
        }
    }
    private var loadJob: Job? = null
    private var mediaLoadJob: Job? = null

    private var resourceId: Long = NO_RESOURCE
    private var state = BrowseState.BROWSE
    private var cells: List<ImmersiveBrowseCell> = emptyList()
    private var pageOffset = 0
    private val folderStack = ArrayDeque<String>()
    private var statusMessage: String? = null
    private var playbackHudVisible = true
    private var currentIsVideo = false
    private var currentTitle = ""
    private var pausedByFocusLoss = false
    private var pausedByLifecycle = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val parsed = DiagnosticXrLaunchArgs.parse(
            intent,
            payloadHolder = payloadHolder,
            defaultReturnTarget = VrPanelReturnTarget.Settings(0),
        )
        val input = (parsed as? DiagnosticXrLaunchArgs.Parsed)?.input
        if (input == null || input.launchMode != VrLaunchMode.RESOURCE_BROWSE || input.resourceId == null) {
            Timber.w("ImmersiveBrowseActivity: missing RESOURCE_BROWSE input, finishing")
            finish()
            return
        }
        resourceId = input.requireResourceId()

        if (!runtime.isNativeAvailable) {
            Timber.w("ImmersiveBrowseActivity: native runtime unavailable, finishing")
            finish()
            return
        }
        checkHandTrackingPermission()
    }

    private fun checkHandTrackingPermission() {
        val granted = ContextCompat.checkSelfPermission(this, HAND_TRACKING_PERMISSION) ==
            PackageManager.PERMISSION_GRANTED
        if (granted) {
            proceedWithInitialization()
        } else {
            ActivityCompat.requestPermissions(this, arrayOf(HAND_TRACKING_PERMISSION), REQUEST_HAND_TRACKING)
        }
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_HAND_TRACKING) {
            proceedWithInitialization()
        }
    }

    private fun proceedWithInitialization() {
        hapticBridge = HudHapticBridge(runtime)
        gridRenderer.upLabel = getString(R.string.vr_browse_up)
        gridRenderer.exitLabel = getString(R.string.vr_hud_exit)
        playbackHud.gridLabel = getString(R.string.vr_browse_grid)
        playbackHud.playLabel = getString(R.string.vr_hud_play)
        playbackHud.pauseLabel = getString(R.string.vr_hud_pause)
        playbackHud.hideLabel = getString(R.string.vr_hud_hide)
        playbackHud.exitLabel = getString(R.string.vr_hud_exit)
        playbackHud.onAction = ::onPlaybackHudAction
        playbackController.onPlaybackError = { runOnUiThread { onMediaOpenFailed() } }

        dispatcher = ImmersiveBrowseInteractionDispatcher(gridRenderer).apply {
            onCellSelected = { cell -> onCellSelected(cell) }
            onPageScroll = { direction -> onPageScroll(direction) }
            onNavigateUp = { onBackRequested() }
            onExit = { exitSession() }
        }
        hudBitmap = Bitmap.createBitmap(
            ImmersiveBrowseGridRenderer.PANEL_WIDTH,
            ImmersiveBrowseGridRenderer.PANEL_HEIGHT,
            Bitmap.Config.ARGB_8888,
        )
        hudCanvas = Canvas(hudBitmap)
        playbackHudBitmap = Bitmap.createBitmap(
            ImmersiveBrowsePlaybackHud.STRIP_WIDTH,
            ImmersiveBrowsePlaybackHud.STRIP_HEIGHT,
            Bitmap.Config.ARGB_8888,
        )
        playbackHudCanvas = Canvas(playbackHudBitmap)

        surfaceView = SurfaceView(this).apply {
            isFocusable = true
            isFocusableInTouchMode = true
            holder.addCallback(this@ImmersiveBrowseActivity)
        }
        setContentView(FrameLayout(this).apply { addView(surfaceView) })
        surfaceView.requestFocus()

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() = onBackRequested()
            }
        )

        loadContent(currentPath = null)
    }

    // ---- content ----

    private fun loadContent(currentPath: String?) {
        // A slower load of the folder just left must not overwrite the grid of the one entered since.
        loadJob?.cancel()
        loadJob = lifecycleScope.launch {
            cells = contentLoader.load(resourceId, currentPath)
            pageOffset = 0
            drawAndPushGrid()
            decodeVisibleThumbnails()
        }
    }

    private fun decodeVisibleThumbnails() {
        val pageSize = gridRenderer.pageSize
        val visible = cells.drop(pageOffset).take(pageSize).filter { !it.isFolder && it.thumbnail == null }
        for (cell in visible) {
            val model = cell.filePath ?: continue
            val isVideo = cell.mediaType == VrMediaType.VIDEO
            lifecycleScope.launch(Dispatchers.Main.immediate) {
                val bitmap = thumbnailDecoder.decode(model, isVideo, CELL_THUMB_PX, CELL_THUMB_PX)
                if (bitmap != null && state == BrowseState.BROWSE) {
                    cell.thumbnail = bitmap
                    drawAndPushGrid()
                }
            }
        }
    }

    private fun drawAndPushGrid() {
        val breadcrumb = folderStack.lastOrNull()?.let { File(it).name } ?: ""
        gridRenderer.layout(cells, pageOffset, canNavigateUp = folderStack.isNotEmpty())
        gridRenderer.draw(
            canvas = hudCanvas,
            cells = cells,
            pageOffset = pageOffset,
            hoveredIndex = dispatcher.hoveredIndex,
            breadcrumb = breadcrumb,
            hoveredHeaderButton = dispatcher.hoveredHeaderButton,
            statusMessage = statusMessage,
        )
        val bytes = copyBitmapToRgba(
            bitmap = hudBitmap,
            width = ImmersiveBrowseGridRenderer.PANEL_WIDTH,
            height = ImmersiveBrowseGridRenderer.PANEL_HEIGHT,
            isPlayback = false,
        ) ?: return
        runtime.queueHud(bytes, ImmersiveBrowseGridRenderer.PANEL_WIDTH, ImmersiveBrowseGridRenderer.PANEL_HEIGHT)
    }

    private fun drawAndPushPlaybackHud() {
        if (isFinishing || isDestroyed || !::playbackHudBitmap.isInitialized) return
        playbackHud.draw(
            canvas = playbackHudCanvas,
            title = currentTitle,
            isVideo = currentIsVideo,
            isPlaying = playbackController.isPlaying(),
        )
        val bytes = copyBitmapToRgba(
            bitmap = playbackHudBitmap,
            width = ImmersiveBrowsePlaybackHud.STRIP_WIDTH,
            height = ImmersiveBrowsePlaybackHud.STRIP_HEIGHT,
            isPlayback = true,
        ) ?: return
        runtime.queueHud(bytes, ImmersiveBrowsePlaybackHud.STRIP_WIDTH, ImmersiveBrowsePlaybackHud.STRIP_HEIGHT)
    }

    private fun copyBitmapToRgba(bitmap: Bitmap, width: Int, height: Int, isPlayback: Boolean): ByteArray? {
        val size = width * height * RGBA_BYTES_PER_PIXEL
        val existingBuffer = if (isPlayback) reusablePlaybackHudBuffer else reusableHudBuffer
        val buffer = existingBuffer?.apply { clear() } ?: ByteBuffer.allocateDirect(size).also {
            if (isPlayback) reusablePlaybackHudBuffer = it else reusableHudBuffer = it
        }
        bitmap.copyPixelsToBuffer(buffer)
        buffer.rewind()
        return runCatching {
            // queueHud copies the array natively before returning, so one array serves every hover repaint.
            val cachedBytes = if (isPlayback) reusablePlaybackHudBytes else reusableHudBytes
            val bytes = cachedBytes?.takeIf { it.size == buffer.remaining() }
                ?: ByteArray(buffer.remaining()).also {
                    if (isPlayback) reusablePlaybackHudBytes = it else reusableHudBytes = it
                }
            buffer.get(bytes)
            bytes
        }.getOrElse {
            Timber.e(it, "ImmersiveBrowseActivity: HUD RGBA copy failed")
            null
        }
    }

    // ---- interaction ----

    @Keep
    fun onNativeRayInteraction(uvX: Float, uvY: Float, isHover: Boolean, isClick: Boolean) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            when (state) {
                BrowseState.BROWSE -> handleBrowseRayInteraction(uvX, uvY, isHover, isClick)
                BrowseState.PLAYBACK -> if (playbackHudVisible) {
                    if (isHover || isClick) armPlaybackHudAutoHide()
                    if (playbackHud.dispatch(uvX, uvY, isHover, isClick)) {
                        if (playbackHud.hoveredAction != ImmersiveBrowsePlaybackHud.Action.NONE) {
                            hapticBridge.triggerHoverFeedback()
                        }
                        drawAndPushPlaybackHud()
                    }
                }
            }
        }
    }

    private fun handleBrowseRayInteraction(uvX: Float, uvY: Float, isHover: Boolean, isClick: Boolean) {
        val previousHover = dispatcher.hoveredIndex
        val previousHeader = dispatcher.hoveredHeaderButton
        val resolved = dispatcher.dispatch(uvX, uvY, isHover, isClick, cells, pageOffset)
        if (resolved != previousHover || dispatcher.hoveredHeaderButton != previousHeader) {
            if (resolved != -1 || dispatcher.hoveredHeaderButton != ImmersiveBrowseGridRenderer.HeaderButton.NONE) {
                hapticBridge.triggerHoverFeedback()
            }
            if (isClick && statusMessage != null) {
                statusMessage = null
            }
            drawAndPushGrid()
        }
    }

    /**
     * S1133: discrete grid steps pushed up from the native input loop while it runs in browse mode.
     * The event ordinals are the `kInputEventGrid*` constants in `xr_session.cpp`.
     */
    @Keep
    fun onNativeInputEvent(eventType: Int) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            when (eventType) {
                INPUT_EVENT_BACK -> onBackRequested()
                INPUT_EVENT_MENU_TOGGLE -> {
                    if (state == BrowseState.PLAYBACK && !playbackHudVisible) {
                        showPlaybackHud()
                    } else {
                        onBackRequested()
                    }
                }
                INPUT_EVENT_HUD_SUMMON -> if (state == BrowseState.PLAYBACK) showPlaybackHud()
                else -> handleGridDirectionEvent(eventType)
            }
        }
    }

    private fun handleGridDirectionEvent(eventType: Int) {
        if (state != BrowseState.BROWSE) return
        val (dx, dy) = when (eventType) {
            INPUT_EVENT_GRID_LEFT -> -1 to 0
            INPUT_EVENT_GRID_RIGHT -> 1 to 0
            INPUT_EVENT_GRID_UP -> 0 to 1
            INPUT_EVENT_GRID_DOWN -> 0 to -1
            else -> return
        }
        statusMessage = null
        val previousHover = dispatcher.hoveredIndex
        val resolved = dispatcher.navigate(dx, dy, cells, pageOffset)
        if (resolved != previousHover) {
            hapticBridge.triggerHoverFeedback()
            drawAndPushGrid()
        }
    }

    @Keep
    fun onNativeSessionFocusChanged(focused: Boolean) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            Timber.d("FMSAND-5595: browse focus=%b", focused)
            if (!focused) {
                if (state == BrowseState.PLAYBACK && playbackController.pause()) {
                    pausedByFocusLoss = true
                    if (playbackHudVisible) drawAndPushPlaybackHud()
                }
            } else if (pausedByFocusLoss) {
                pausedByFocusLoss = false
                if (state == BrowseState.PLAYBACK && !pausedByLifecycle) {
                    playbackController.resume()
                    if (playbackHudVisible) drawAndPushPlaybackHud()
                }
            }
        }
    }

    private fun onCellSelected(cell: ImmersiveBrowseCell) {
        hapticBridge.triggerClickFeedback()
        if (cell.isFolder) {
            cell.folderPath?.let { path ->
                folderStack.addLast(path)
                loadContent(path)
            }
            return
        }
        selectMedia(cell)
    }

    private fun onPageScroll(direction: Int) {
        val pageSize = gridRenderer.pageSize
        val next = pageOffset + direction * pageSize
        if (next < 0 || next >= cells.size) return
        hapticBridge.triggerClickFeedback()
        pageOffset = next
        drawAndPushGrid()
        decodeVisibleThumbnails()
    }

    private fun selectMedia(cell: ImmersiveBrowseCell) {
        val path = cell.filePath ?: return
        Timber.d("FMSAND-5595: browse select type=%s label=%s", cell.mediaType, cell.label)
        mediaLoadJob?.cancel()
        statusMessage = null
        pausedByFocusLoss = false
        pausedByLifecycle = false
        state = BrowseState.PLAYBACK
        currentIsVideo = cell.mediaType == VrMediaType.VIDEO
        currentTitle = cell.label
        runtime.setInputMode(DiagnosticXrRuntime.INPUT_MODE_PLAYER)
        playbackHud.resetInteraction()
        runtime.setHudQuadSize(
            PLAYBACK_STRIP_QUAD_WIDTH_M,
            PLAYBACK_STRIP_QUAD_HEIGHT_M,
            PLAYBACK_STRIP_QUAD_OFFSET_Y_M,
        )
        playbackHudVisible = true
        runtime.setHudVisible(true)
        drawAndPushPlaybackHud()
        armPlaybackHudAutoHide()

        val uri = if (path.startsWith("/")) Uri.fromFile(File(path)) else Uri.parse(path)
        if (currentIsVideo) {
            if (!playbackController.playVideo(uri, cell.label)) {
                onMediaOpenFailed()
            } else {
                drawAndPushPlaybackHud()
            }
        } else {
            mediaLoadJob = lifecycleScope.launch {
                val ok = playbackController.playImage(uri, cell.label)
                if (!ok && state == BrowseState.PLAYBACK && !isDestroyed) {
                    onMediaOpenFailed()
                }
            }
        }
    }

    private fun onMediaOpenFailed() {
        mediaLoadJob?.cancel()
        statusMessage = getString(R.string.vr_browse_open_failed)
        Toast.makeText(this, R.string.vr_browse_open_failed, Toast.LENGTH_SHORT).show()
        returnToBrowse()
    }

    private fun onPlaybackHudAction(action: ImmersiveBrowsePlaybackHud.Action) {
        hapticBridge.triggerClickFeedback()
        when (action) {
            ImmersiveBrowsePlaybackHud.Action.BACK_TO_GRID -> returnToBrowse()
            ImmersiveBrowsePlaybackHud.Action.PLAY_PAUSE -> {
                playbackController.togglePlayPause()
                pausedByFocusLoss = false
                pausedByLifecycle = false
                drawAndPushPlaybackHud()
                armPlaybackHudAutoHide()
            }
            ImmersiveBrowsePlaybackHud.Action.HIDE -> {
                hudAutoHideHandler.removeCallbacks(hudHideRunnable)
                playbackHudVisible = false
                runtime.setHudVisible(false)
            }
            ImmersiveBrowsePlaybackHud.Action.EXIT -> exitSession()
            ImmersiveBrowsePlaybackHud.Action.NONE -> Unit
        }
    }

    private fun showPlaybackHud() {
        if (state != BrowseState.PLAYBACK) return
        runtime.setHudQuadSize(
            PLAYBACK_STRIP_QUAD_WIDTH_M,
            PLAYBACK_STRIP_QUAD_HEIGHT_M,
            PLAYBACK_STRIP_QUAD_OFFSET_Y_M,
        )
        playbackHudVisible = true
        runtime.setHudVisible(true)
        drawAndPushPlaybackHud()
        armPlaybackHudAutoHide()
    }

    private fun armPlaybackHudAutoHide() {
        hudAutoHideHandler.removeCallbacks(hudHideRunnable)
        if (state == BrowseState.PLAYBACK && playbackHudVisible) {
            hudAutoHideHandler.postDelayed(hudHideRunnable, PLAYBACK_HUD_AUTO_HIDE_MS)
        }
    }

    private fun onBackRequested() {
        Timber.d("FMSAND-5595: browse back state=%s depth=%d", state, folderStack.size)
        when {
            state == BrowseState.PLAYBACK -> returnToBrowse()
            folderStack.isNotEmpty() -> {
                statusMessage = null
                folderStack.removeLast()
                loadContent(folderStack.lastOrNull())
            }
            else -> exitSession()
        }
    }

    private fun exitSession() {
        hudAutoHideHandler.removeCallbacks(hudHideRunnable)
        mediaLoadJob?.cancel()
        renderThread?.requestExit() ?: finish()
    }

    private fun returnToBrowse() {
        hudAutoHideHandler.removeCallbacks(hudHideRunnable)
        mediaLoadJob?.cancel()
        pausedByFocusLoss = false
        pausedByLifecycle = false
        playbackController.stop()
        state = BrowseState.BROWSE
        playbackHudVisible = true
        // Re-assert the browse quad: playback used the lower-third strip, and the runtime is process-wide.
        runtime.setHudQuadSize(BROWSE_QUAD_WIDTH_M, BROWSE_QUAD_HEIGHT_M, BROWSE_QUAD_OFFSET_Y_M)
        runtime.setHudVisible(true)
        runtime.setInputMode(DiagnosticXrRuntime.INPUT_MODE_BROWSE)
        drawAndPushGrid()
    }

    // ---- OpenXR session lifecycle ----

    override fun surfaceCreated(holder: SurfaceHolder) {
        surface = holder.surface
        maybeStartRenderThread()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surface = null
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && !windowFocusedDeferred.isCompleted) {
            windowFocusedDeferred.complete(Unit)
        }
    }

    private fun maybeStartRenderThread() {
        val activeSurface = surface ?: return
        if (renderThreadStarted) return
        renderThreadStarted = true
        renderThread = DiagnosticXrRenderThread(
            activity = this,
            surface = activeSurface,
            runtime = runtime,
            textureBytes = neutralTexture(),
            textureWidth = INIT_TEXTURE_DIM,
            textureHeight = INIT_TEXTURE_DIM,
            windowFocused = windowFocusedDeferred,
            onSessionReady = { runOnUiThread { onSessionReady() } },
            onExitDelivered = { runOnUiThread { if (!isFinishing) finish() } },
            onStartFailed = { result -> runOnUiThread { onStartFailed(result) } },
        ).also { it.start() }
    }

    private fun onSessionReady() {
        if (state == BrowseState.PLAYBACK) {
            runtime.setHudQuadSize(
                PLAYBACK_STRIP_QUAD_WIDTH_M,
                PLAYBACK_STRIP_QUAD_HEIGHT_M,
                PLAYBACK_STRIP_QUAD_OFFSET_Y_M,
            )
            runtime.setHudVisible(playbackHudVisible)
            runtime.setInputMode(DiagnosticXrRuntime.INPUT_MODE_PLAYER)
            if (playbackHudVisible) drawAndPushPlaybackHud()
        } else {
            // The XR runtime is a process singleton, so the browser must assert its own HUD quad size or
            // it inherits whatever the previous mode left (the tiny banner) - the "micro-browser" (S1116).
            runtime.setHudQuadSize(BROWSE_QUAD_WIDTH_M, BROWSE_QUAD_HEIGHT_M, BROWSE_QUAD_OFFSET_Y_M)
            runtime.setHudVisible(true)
            // S1133: the input mode is inherited from the previous mode exactly like the quad size is,
            // so the browser asserts thumbstick-as-grid here rather than trusting the native default.
            runtime.setInputMode(DiagnosticXrRuntime.INPUT_MODE_BROWSE)
            drawAndPushGrid()
        }
    }

    private fun onStartFailed(result: DiagnosticXrNativeResult) {
        Timber.w("ImmersiveBrowseActivity: render start failed -> %s", result)
        finish()
    }

    private fun neutralTexture(): ByteArray {
        val bytes = ByteArray(INIT_TEXTURE_DIM * INIT_TEXTURE_DIM * RGBA_BYTES_PER_PIXEL)
        for (i in bytes.indices step RGBA_BYTES_PER_PIXEL) {
            bytes[i] = BACKDROP_RED
            bytes[i + 1] = BACKDROP_GREEN
            bytes[i + 2] = BACKDROP_BLUE
            bytes[i + ALPHA_OFFSET] = BACKDROP_ALPHA
        }
        return bytes
    }

    // ---- lifecycle teardown ----

    override fun onPause() {
        super.onPause()
        hudAutoHideHandler.removeCallbacks(hudHideRunnable)
        if (state == BrowseState.PLAYBACK && playbackController.pause()) {
            pausedByLifecycle = true
            if (playbackHudVisible) drawAndPushPlaybackHud()
        }
    }

    override fun onStop() {
        super.onStop()
        hudAutoHideHandler.removeCallbacks(hudHideRunnable)
        if (state == BrowseState.PLAYBACK && playbackController.pause()) {
            pausedByLifecycle = true
        }
    }

    override fun onResume() {
        super.onResume()
        if (pausedByLifecycle) {
            pausedByLifecycle = false
            if (state == BrowseState.PLAYBACK && !pausedByFocusLoss) {
                playbackController.resume()
                if (playbackHudVisible) drawAndPushPlaybackHud()
                armPlaybackHudAutoHide()
            }
        }
    }

    override fun onDestroy() {
        hudAutoHideHandler.removeCallbacks(hudHideRunnable)
        mediaLoadJob?.cancel()
        playbackController.stop()
        thumbnailDecoder.release()
        renderThread?.requestExit()
        // S1640: unsubscribe at the terminal boundary, never in surfaceDestroyed - the surface is
        // recreated while the activity lives, and removing there would leave it without callbacks.
        if (::surfaceView.isInitialized) {
            surfaceView.holder.removeCallback(this)
        }
        super.onDestroy()
    }

    private companion object {
        const val HAND_TRACKING_PERMISSION = "com.oculus.permission.HAND_TRACKING"
        const val REQUEST_HAND_TRACKING = 0x963
        const val RGBA_BYTES_PER_PIXEL = 4
        const val ALPHA_OFFSET = 3
        const val CELL_THUMB_PX = 384

        // S1133: mirrors kInputEventGrid* in xr_session.cpp - keep both sides in step.
        const val INPUT_EVENT_HUD_SUMMON = 3
        const val INPUT_EVENT_MENU_TOGGLE = 6
        const val INPUT_EVENT_GRID_LEFT = 7
        const val INPUT_EVENT_GRID_RIGHT = 8
        const val INPUT_EVENT_GRID_UP = 9
        const val INPUT_EVENT_GRID_DOWN = 10
        const val INPUT_EVENT_BACK = 11

        // S1116: browse HUD quad in metres (2:1). The banner default is 0.30x0.113 m and the player
        // panel is a wide strip since S1228 - the browser needs its own large readable surface, so
        // it asserts this size on session-ready.
        const val BROWSE_QUAD_WIDTH_M = 0.80f
        const val BROWSE_QUAD_HEIGHT_M = 0.40f

        // S1228: the browser is the content being read, not an overlay on it, so it stays centred
        // in view. Only the player strip takes a negative offset.
        const val BROWSE_QUAD_OFFSET_Y_M = 0.0f
        const val PLAYBACK_STRIP_QUAD_WIDTH_M = 1.40f
        const val PLAYBACK_STRIP_QUAD_HEIGHT_M = 0.197f
        const val PLAYBACK_STRIP_QUAD_OFFSET_Y_M = -0.30f
        const val PLAYBACK_HUD_AUTO_HIDE_MS = 15_000L
        const val INIT_TEXTURE_DIM = 64
        const val NO_RESOURCE = -1L
        const val BACKDROP_RED: Byte = 12
        const val BACKDROP_GREEN: Byte = 12
        const val BACKDROP_BLUE: Byte = 20
        const val BACKDROP_ALPHA: Byte = -1 // 0xFF opaque
    }
}
