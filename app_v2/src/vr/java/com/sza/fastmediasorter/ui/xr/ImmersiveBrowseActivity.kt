package com.sza.fastmediasorter.ui.xr

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Bundle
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
import com.sza.fastmediasorter.core.xr.PlayerStateSnapshot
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
import com.sza.fastmediasorter.ui.xr.browse.ImmersiveThumbnailDecoder
import com.sza.fastmediasorter.ui.xr.helpers.HudHapticBridge
import com.sza.fastmediasorter.ui.xr.helpers.ProjectionType
import com.sza.fastmediasorter.ui.xr.helpers.StereoLayout
import com.sza.fastmediasorter.ui.xr.helpers.VrContinuationResolver
import com.sza.fastmediasorter.ui.xr.helpers.VrPlaybackPanel
import com.sza.fastmediasorter.ui.xr.helpers.VrPlaybackSession
import com.sza.fastmediasorter.ui.xr.helpers.VrPlaybackTools
import com.sza.fastmediasorter.ui.xr.helpers.XrInputEvent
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
 *
 * A picked tile is watched in the same [VrPlaybackSession] and with the same [VrPlaybackPanel] as a file
 * opened from the flat player. The grid and the panel draw into one texture, so only one of them is
 * active at a time.
 */
@AndroidEntryPoint
class ImmersiveBrowseActivity : ComponentActivity(), SurfaceHolder.Callback {
    // S2930: BaseActivity is generic over a ViewBinding, so the locale wrapper is applied directly here.
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.applyLocale(newBase))
    }

    @Inject lateinit var tools: VrPlaybackTools

    private val runtime: DiagnosticXrRuntime
        get() = tools.runtime.get()

    @Inject lateinit var continuationResolver: VrContinuationResolver

    @Inject lateinit var payloadHolder: VrLaunchPayloadHolder

    @Inject lateinit var contentLoader: ImmersiveBrowseContentLoader

    @Inject lateinit var thumbnailDecoder: ImmersiveThumbnailDecoder

    private enum class BrowseState { BROWSE, PLAYBACK }

    private var renderThread: DiagnosticXrRenderThread? = null
    private var surface: android.view.Surface? = null
    private lateinit var surfaceView: SurfaceView
    private var windowFocusedDeferred = CompletableDeferred<Unit>()
    private var renderThreadStarted = false
    private var isNativeReady = false

    private val gridRenderer = ImmersiveBrowseGridRenderer()
    private lateinit var dispatcher: ImmersiveBrowseInteractionDispatcher
    private lateinit var hapticBridge: HudHapticBridge
    private lateinit var panel: VrPlaybackPanel
    private lateinit var session: VrPlaybackSession
    private lateinit var hudBitmap: Bitmap
    private lateinit var hudCanvas: Canvas
    private var reusableHudBuffer: ByteBuffer? = null
    private var reusableHudBytes: ByteArray? = null
    private var loadJob: Job? = null

    private var resourceId: Long = NO_RESOURCE
    private var state = BrowseState.BROWSE
    private var cells: List<ImmersiveBrowseCell> = emptyList()
    private var pageOffset = 0
    private val folderStack = ArrayDeque<String>()
    private var statusMessage: String? = null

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
        buildSession()
        lifecycleScope.launch { session.follow(continuationResolver.resolve(input)) }
        checkHandTrackingPermission()
    }

    private fun buildSession() {
        panel = VrPlaybackPanel(
            context = this,
            runtime = runtime,
            scope = lifecycleScope,
            legendPreferences = tools.legendPreferences,
            settingsReader = tools.hudSettingsReader,
            mode = VrPlaybackPanel.Mode(strip = true, gridButton = true),
            host = PanelHost(),
        )
        session = VrPlaybackSession(tools, lifecycleScope, panel, SessionHost())
    }

    private val isScreenActive: Boolean get() = !isFinishing && !isDestroyed

    private inner class PanelHost : VrPlaybackPanel.Host {
        override val isActive: Boolean get() = isScreenActive
        override val currentFps: Float get() = renderThread?.currentFps ?: 0f
        override fun onPlayPause() = session.togglePlayPause()
        override fun onStep(forward: Boolean) = session.step(forward)
        override fun onGrid() = returnToBrowse()
        override fun onExit() = exitSession()

        override fun onParallaxShift(depth: Float) {
            renderThread?.setParallaxShift(depth)
        }
    }

    /** No flat player waits behind the grid, so there is no state to take over and none to give back. */
    private inner class SessionHost : VrPlaybackSession.Host {
        override val isActive: Boolean get() = isScreenActive
        override val isReady: Boolean get() = isNativeReady
        override fun snapshot(): PlayerStateSnapshot? = null
        override fun storedFormatKey(source: VrPlaybackSource): String? = null
        override fun rememberPosition() = Unit
        override fun forgetPosition() = Unit

        // A file the list led to keeps the viewer in the list; its name on the strip says what happened.
        override fun onItemFailed(stepped: Boolean, playbackError: String?) {
            if (!stepped) onMediaOpenFailed()
        }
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
            // A tile of the folder just left can be opened while this one loads; the panel owns the quad then.
            if (state == BrowseState.PLAYBACK) return@launch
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
        ) ?: return
        runtime.queueHud(bytes, ImmersiveBrowseGridRenderer.PANEL_WIDTH, ImmersiveBrowseGridRenderer.PANEL_HEIGHT)
    }

    private fun copyBitmapToRgba(bitmap: Bitmap, width: Int, height: Int): ByteArray? {
        val size = width * height * RGBA_BYTES_PER_PIXEL
        val buffer = reusableHudBuffer?.apply { clear() }
            ?: ByteBuffer.allocateDirect(size).also { reusableHudBuffer = it }
        bitmap.copyPixelsToBuffer(buffer)
        buffer.rewind()
        return runCatching {
            // queueHud copies the array natively before returning, so one array serves every hover repaint.
            val bytes = reusableHudBytes?.takeIf { it.size == buffer.remaining() }
                ?: ByteArray(buffer.remaining()).also { reusableHudBytes = it }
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
            if (!isScreenActive) return@runOnUiThread
            when (state) {
                BrowseState.BROWSE -> handleBrowseRayInteraction(uvX, uvY, isHover, isClick)
                BrowseState.PLAYBACK -> panel.onRay(uvX, uvY, isHover, isClick)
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
     * S1133: over the grid the thumbstick arrives as discrete steps; over a file the presses belong to
     * the playback panel, and what it leaves goes one level up.
     */
    @Keep
    fun onNativeInputEvent(eventType: Int) {
        runOnUiThread {
            if (!isScreenActive) return@runOnUiThread
            val isMenuOverGrid = state == BrowseState.BROWSE && eventType == XrInputEvent.MENU_TOGGLE
            when {
                eventType == XrInputEvent.BACK || isMenuOverGrid -> onBackRequested()
                state == BrowseState.PLAYBACK -> panel.onInputEvent(eventType)
                else -> handleGridDirectionEvent(eventType)
            }
        }
    }

    private fun handleGridDirectionEvent(eventType: Int) {
        val (dx, dy) = when (eventType) {
            XrInputEvent.GRID_LEFT -> -1 to 0
            XrInputEvent.GRID_RIGHT -> 1 to 0
            XrInputEvent.GRID_UP -> 0 to 1
            XrInputEvent.GRID_DOWN -> 0 to -1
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
            if (isScreenActive) session.onFocusChanged(focused)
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

    /** The folder becomes the list the session pages through; its subfolders are not part of it. */
    private fun selectMedia(cell: ImmersiveBrowseCell) {
        val items = cells.mapNotNull(::playlistItem)
        val index = items.indexOfFirst { it.sourcePath == cell.filePath }
        if (index < 0) {
            onMediaOpenFailed()
            return
        }
        Timber.d("FMSAND-5932: VR grid resolves format for %s", cell.label)
        Timber.d("FMSAND-5934: VR grid opens item %d of %d", index, items.size)
        statusMessage = null
        state = BrowseState.PLAYBACK
        runtime.setInputMode(DiagnosticXrRuntime.INPUT_MODE_PLAYER)
        panel.attach()
        session.open(items, index)
        // A file that fails at once is back on the grid when this returns, and the panel stays away.
        session.load()
        panel.present()
    }

    private fun playlistItem(cell: ImmersiveBrowseCell): VrPlaylistItem? {
        val path = cell.filePath
        val source = path?.let { VrPlaybackSource.fromAddress(it, cell.label) }
        return source?.let { VrPlaylistItem(it, cell.mediaType, sourcePath = path) }
    }

    private fun onMediaOpenFailed() {
        statusMessage = getString(R.string.vr_browse_open_failed)
        Toast.makeText(this, R.string.vr_browse_open_failed, Toast.LENGTH_SHORT).show()
        returnToBrowse()
    }

    private fun onBackRequested() {
        when {
            state == BrowseState.PLAYBACK -> if (!panel.onInputEvent(XrInputEvent.BACK)) returnToBrowse()
            folderStack.isNotEmpty() -> {
                statusMessage = null
                folderStack.removeLast()
                loadContent(folderStack.lastOrNull())
            }
            else -> exitSession()
        }
    }

    private fun exitSession() {
        renderThread?.requestExit() ?: finish()
    }

    private fun returnToBrowse() {
        val watched = session.current?.sourcePath
        session.leaveList()
        // The panel goes before the grid is drawn: a late repaint of the strip would cover it.
        panel.detach()
        state = BrowseState.BROWSE
        val watchedCell = cells.indexOfFirst { !it.isFolder && it.filePath == watched }
        if (watchedCell >= 0) pageOffset = watchedCell - watchedCell % gridRenderer.pageSize
        Timber.d("FMSAND-5934: VR grid is back at cell %d", watchedCell)
        showGrid()
        decodeVisibleThumbnails()
    }

    /**
     * Asserts all the grid needs of the runtime, which is one for the process and keeps what the last
     * mode left: the strip's quad (S1116), the player's thumbstick (S1133), and a sphere or hemisphere
     * the grid would otherwise be drawn inside (S1222).
     */
    private fun showGrid() {
        runtime.setRenderConfig(ProjectionType.FLAT.value, StereoLayout.MONO.value)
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
        isNativeReady = true
        if (state == BrowseState.BROWSE) {
            showGrid()
        } else {
            session.startDeferred()
            panel.present()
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
        if (::session.isInitialized) session.onScreenPaused()
    }

    override fun onResume() {
        super.onResume()
        if (::session.isInitialized) session.onScreenResumed()
    }

    override fun onDestroy() {
        if (::session.isInitialized) {
            session.dispose()
            panel.release()
        }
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

        // S1116: browse HUD quad in metres (2:1). The banner default is 0.30x0.113 m and the player
        // panel is a wide strip since S1228 - the browser needs its own large readable surface, so
        // it asserts this size on session-ready.
        const val BROWSE_QUAD_WIDTH_M = 0.80f
        const val BROWSE_QUAD_HEIGHT_M = 0.40f

        // S1228: the browser is the content being read, not an overlay on it, so it stays centred
        // in view. Only the player strip takes a negative offset.
        const val BROWSE_QUAD_OFFSET_Y_M = 0.0f
        const val INIT_TEXTURE_DIM = 64
        const val NO_RESOURCE = -1L
        const val BACKDROP_RED: Byte = 12
        const val BACKDROP_GREEN: Byte = 12
        const val BACKDROP_BLUE: Byte = 20
        const val BACKDROP_ALPHA: Byte = -1 // 0xFF opaque
    }
}
