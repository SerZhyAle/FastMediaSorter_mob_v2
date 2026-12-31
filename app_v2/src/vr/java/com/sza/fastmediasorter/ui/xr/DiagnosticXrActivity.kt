package com.sza.fastmediasorter.ui.xr

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.OpenableColumns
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
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.annotation.Keep
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.core.util.LocaleHelper
import com.sza.fastmediasorter.core.xr.PlayerStateSnapshot
import com.sza.fastmediasorter.core.xr.VrLaunchInput
import com.sza.fastmediasorter.core.xr.VrLaunchMode
import com.sza.fastmediasorter.core.xr.VrLaunchPayloadHolder
import com.sza.fastmediasorter.core.xr.VrLaunchResult
import com.sza.fastmediasorter.core.xr.VrLaunchSourceKind
import com.sza.fastmediasorter.core.xr.VrLaunchUnavailableReason
import com.sza.fastmediasorter.core.xr.VrMediaType
import com.sza.fastmediasorter.core.xr.VrPanelReturnTarget
import com.sza.fastmediasorter.core.xr.XrEnvironmentDetector
import com.sza.fastmediasorter.core.xr.input.DiagnosticXrInputExitHandler
import com.sza.fastmediasorter.core.xr.runtime.DiagnosticXrNativeResult
import com.sza.fastmediasorter.core.xr.runtime.DiagnosticXrRuntime
import com.sza.fastmediasorter.ui.xr.helpers.ProjectionType
import com.sza.fastmediasorter.ui.xr.helpers.RenderConfig
import com.sza.fastmediasorter.ui.xr.helpers.StereoLayout
import com.sza.fastmediasorter.ui.xr.helpers.VrContinuationResolver
import com.sza.fastmediasorter.ui.xr.helpers.VrPanelReturnDispatcher
import com.sza.fastmediasorter.ui.xr.helpers.VrPlaybackPanel
import com.sza.fastmediasorter.ui.xr.helpers.VrPlaybackSession
import com.sza.fastmediasorter.ui.xr.helpers.VrPlaybackTools
import com.sza.fastmediasorter.ui.xr.helpers.VrReachedPlaybackKeeper
import com.sza.fastmediasorter.ui.xr.helpers.VrReachedPositionStore
import com.sza.fastmediasorter.ui.xr.helpers.VrTextureDecoder
import com.sza.fastmediasorter.ui.xr.helpers.XrInputEvent
import com.sza.fastmediasorter.utils.applySystemBarInsetPadding
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import javax.inject.Inject

/** S0282: dedicated OpenXR session host Activity with dynamic playlist. */
@AndroidEntryPoint
class DiagnosticXrActivity : ComponentActivity(), SurfaceHolder.Callback {
    // S2930: BaseActivity is generic over a ViewBinding, so the locale wrapper is applied directly here.
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.applyLocale(newBase))
    }

    @Inject lateinit var tools: VrPlaybackTools

    private val runtime: DiagnosticXrRuntime
        get() = tools.runtime.get()

    @Inject lateinit var continuationResolver: VrContinuationResolver

    @Inject lateinit var exitHandler: DiagnosticXrInputExitHandler

    @Inject lateinit var payloadHolder: VrLaunchPayloadHolder

    @Inject @IoDispatcher
    lateinit var ioDispatcher: CoroutineDispatcher

    @Inject lateinit var reachedPositionStore: VrReachedPositionStore

    @Inject lateinit var environmentDetector: XrEnvironmentDetector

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

    private lateinit var panel: VrPlaybackPanel
    private lateinit var session: VrPlaybackSession

    private var resolvedContentDisplayName: String? = null

    // A pause tore down a session the viewer did not end. The way back to the flat player waits for
    // onResume: opened from the pause, it would jump over whatever the viewer has just switched to.
    private var sessionCutByPause = false

    private var launchedSource: VrPlaybackSource? = null

    // A launch that fails its preflight is delivered back without a session ever being built.
    private val reachedPlayback: VrReachedPlaybackKeeper by lazy {
        VrReachedPlaybackKeeper(
            playerProvider = { builtSession?.player },
            pausedByFocusLoss = { builtSession?.isFilmHeld == true },
            filePathProvider = ::flatPlayerPath,
            savePosition = ::saveReachedPosition,
            slideshowRunning = { builtSession?.slideshowChange },
        )
    }

    private val builtSession: VrPlaybackSession? get() = if (::session.isInitialized) session else null

    @Volatile private var sessionReady: Boolean = false

    // S0382 Phase 04: gates render-thread start until the off-main-thread initial decode has
    // populated the texture buffer. The render thread takes the buffer by value at construction,
    // so starting before this is set could present an empty/black first frame.
    @Volatile private var initialDecodeComplete: Boolean = false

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
            reachedProvider = { reachedPlayback.reached() },
            environmentProvider = { environmentDetector.detect() },
        )
    }

    // Decoded asset, owned by the Activity until handed off to the render thread.
    private var textureBytes: ByteArray = ByteArray(0)
    private var textureWidth: Int = 0
    private var textureHeight: Int = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (isRestoredWithoutPayload(savedInstanceState)) {
            Timber.i("DiagnosticXrActivity: restored without its launch payload, closing")
            finish()
        } else {
            openSession()
        }
    }

    /**
     * The launch payload lives in memory only. A session the system restores after process death has a
     * token with nothing behind it, and parsing that would open the diagnostic pictures instead of the
     * viewer's film. The film's own position is already stored, so closing loses nothing.
     */
    private fun isRestoredWithoutPayload(savedInstanceState: Bundle?): Boolean {
        val token = intent.getStringExtra(VrLaunchInput.EXTRA_LAUNCH_INPUT_TOKEN)
        return savedInstanceState != null && token != null && payloadHolder.peek<Any>(token) == null
    }

    private fun openSession() {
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
        buildSession()
        lifecycleScope.launch {
            session.follow(continuationResolver.resolve(launchInput))
            materialiseContentLaunchUri()
            if (prepareLaunchMedia()) {
                launchedSource = session.current?.source
                checkHandTrackingPermission()
            }
        }
    }

    private fun buildSession() {
        panel = VrPlaybackPanel(
            context = this,
            runtime = runtime,
            scope = lifecycleScope,
            legendPreferences = tools.legendPreferences,
            settingsReader = tools.hudSettingsReader,
            // S0964: a launch of the viewer's own file shows the controls, the sample list its banner.
            mode = VrPlaybackPanel.Mode(
                strip = launchInput.launchMode == VrLaunchMode.FILE_URI,
                gridButton = false,
            ),
            host = PanelHost(),
        )
        session = VrPlaybackSession(tools, lifecycleScope, panel, SessionHost())
    }

    private inner class PanelHost : VrPlaybackPanel.Host {
        override val isActive: Boolean get() = isScreenActive
        override val currentFps: Float get() = renderThread?.currentFps ?: 0f
        override fun onPlayPause() = session.togglePlayPause()
        override fun onStep(forward: Boolean) = session.step(forward)
        override fun onGrid() = Unit

        // S0283: 0..1 becomes a horizontal shift between the eyes in the render thread.
        override fun onParallaxShift(depth: Float) {
            renderThread?.setParallaxShift(depth)
        }

        // S1232: through the render thread, never straight to the return dispatcher. Finishing the
        // Activity while the native session still runs skips the EGL/OpenXR teardown and the next entry
        // fails as AlreadyRunning; onRenderThreadExit delivers the return.
        override fun onExit() {
            renderThread?.requestExit()
        }
    }

    private inner class SessionHost : VrPlaybackSession.Host {
        override val isActive: Boolean get() = isScreenActive
        override val isReady: Boolean get() = sessionReady
        override fun snapshot(): PlayerStateSnapshot? = launchInput.snapshot

        // The launched file may be a cached copy; the player stored the choice under the original path.
        override fun storedFormatKey(source: VrPlaybackSource): String? =
            launchInput.snapshot?.fileUriString?.takeIf { source == launchedSource }

        override fun rememberPosition() = reachedPlayback.remember()

        override fun forgetPosition() = reachedPlayback.forget()

        override fun onItemFailed(stepped: Boolean, playbackError: String?) {
            // The strip names the problem too, but it may be hidden.
            if (playbackError != null) {
                val text = "Playback Error: $playbackError"
                Toast.makeText(this@DiagnosticXrActivity, text, Toast.LENGTH_LONG).show()
            }
        }
    }

    private val isScreenActive: Boolean get() = !isFinishing && !isDestroyed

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
    private suspend fun prepareInitialFrame(): Boolean {
        // S1233: the launched item, not the head of the list - entering immersive on the tenth file of
        // a folder used to decode the first one instead.
        val first = session.current?.takeIf { it.isStill }?.source
        session.prepareFormat()
        if (first != null) {
            if (takeFirstFrame(session.decoder.decode(first))) return true
            if (launchInput.launchMode == VrLaunchMode.FILE_URI) {
                Timber.w("Failed to decode initial launch image %s, returning DecoderFailed", first.displayName)
                returnDispatcher.deliverReturnAndFinish(
                    VrLaunchResult.Unavailable(VrLaunchUnavailableReason.DecoderFailed)
                )
                return false
            }
            Timber.w("Failed to decode initial image %s, falling back to bundled", first.displayName)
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
        val prepared: Pair<List<VrPlaylistItem>, Int> = when (launchInput.launchMode) {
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
                listOf(VrPlaylistItem(stream, launchInput.mediaType)) to 0
            } else {
                val launchSource = resolveSingleLaunchSource(launchInput)
                if (launchSource == null) {
                    Timber.w("DiagnosticXrActivity: invalid launch fileUriString=%s", launchInput.fileUriString)
                    returnDispatcher.deliverReturnAndFinish(
                        VrLaunchResult.Unavailable(VrLaunchUnavailableReason.InvalidUri)
                    )
                    return false
                }
                // S1233: the caller may hand over the surrounding resource list so PREV/NEXT have
                // somewhere to go. Absent or unusable, this stays the single-element list it was.
                resolveCarriedPlaylist(launchInput)
                    ?: (listOf(VrPlaylistItem(launchSource, launchInput.mediaType)) to 0)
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
        session.open(prepared.first, prepared.second)
        return true
    }

    /**
     * S1233: turn the caller's ordered entries into openable items, paired with the launched item's
     * index inside the surviving list. Null means "no usable list" - the caller either sent none, sent
     * one too short to navigate, or the launched entry itself does not resolve here.
     */
    private fun resolveCarriedPlaylist(input: VrLaunchInput): Pair<List<VrPlaylistItem>, Int>? {
        if (input.playlist.size < MIN_NAVIGABLE_PLAYLIST_SIZE) return null
        val items = mutableListOf<VrPlaylistItem>()
        var launchedIndex = -1
        input.playlist.forEachIndexed { index, entry ->
            val source = presentSource(entry.fileUriString, entry.displayTitle) ?: return@forEachIndexed
            if (index == input.playlistIndex) launchedIndex = items.size
            items += VrPlaylistItem(source, entry.mediaType, entry.sourcePath)
        }
        // A list whose launched entry vanished (deleted between launch and here) would start playback
        // on an unrelated file, which is worse than not navigating at all.
        val usable = launchedIndex >= 0 && items.size >= MIN_NAVIGABLE_PLAYLIST_SIZE
        if (!usable) {
            Timber.w("Carried playlist unusable (resolved=${items.size}, launchedIndex=$launchedIndex)")
        }
        return if (usable) items to launchedIndex else null
    }

    private fun resolveSingleLaunchSource(input: VrLaunchInput): VrPlaybackSource? {
        val address = runCatching { input.requireFileUriString() }.getOrNull()
        return address?.let { presentSource(it, resolvedContentDisplayName ?: input.displayTitle) }
    }

    /** A live address is a launch of its own kind, never a file of a list. */
    private fun presentSource(address: String, title: String?): VrPlaybackSource? =
        VrPlaybackSource.fromAddress(address, title)?.takeIf { it.isPresent && !it.isLive }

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

    private fun scanMediaFiles(): List<VrPlaylistItem> {
        val pictureDir = File("/sdcard/Pictures/FastMediaSorterVrTest")
        val movieDir = File("/sdcard/Movies/FastMediaSorterVrTest")

        // S1233: the scan keeps deriving the type from the filename - a filesystem walk of the test
        // folder has no typed source to carry, unlike a launch coming from the player.
        val playlist = VR_TEST_MEDIA_ORDER.mapNotNull { filename ->
            val isVideo = isVideoFilename(filename)
            val dir = if (isVideo) movieDir else pictureDir
            File(dir, filename).takeIf { file -> file.isFile }?.let { file ->
                VrPlaylistItem(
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

    private suspend fun decodeBundledAsset(): Boolean {
        panel.showItem(
            name = "vr_diagnostic_360_mono.jpg (bundled)",
            isLive = false,
            config = RenderConfig(ProjectionType.SPHERE_360, StereoLayout.MONO),
        )
        return takeFirstFrame(session.decoder.decodeBundled())
    }

    /** The render thread takes its first texture by value, so the Activity holds it until then. */
    private fun takeFirstFrame(decoded: VrTextureDecoder.Decoded?): Boolean {
        if (decoded == null) return false
        textureBytes = decoded.bytes
        textureWidth = decoded.width
        textureHeight = decoded.height
        return true
    }

    @Keep
    fun onNativeInputEvent(eventType: Int) {
        runOnUiThread {
            if (!isScreenActive) return@runOnUiThread
            val isConsumed = panel.onInputEvent(eventType)
            if (!isConsumed && eventType == XrInputEvent.BACK) renderThread?.requestExit()
        }
    }

    /** Raised about every 12 ms; nothing on this path may repaint per tick (S0290). */
    @Keep
    fun onNativeRayInteraction(uvX: Float, uvY: Float, isHover: Boolean, isClick: Boolean) {
        runOnUiThread {
            if (isScreenActive) panel.onRay(uvX, uvY, isHover, isClick)
        }
    }

    @Keep
    fun onNativeSessionFocusChanged(focused: Boolean) {
        runOnUiThread {
            if (isScreenActive) session.onFocusChanged(focused)
        }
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
        if (sessionCutByPause) {
            if (!isFinishing) returnDispatcher.deliverReturnAndFinish(VrLaunchResult.CompletedNormally)
            return
        }
        if (::surfaceView.isInitialized && surfaceView.holder.surface.isValid) {
            maybeStartRenderThread("onResume")
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // singleTask hands a new launch to this instance, whose own session is over: without a fresh
        // instance onResume would answer the new launch with the return of the old one.
        if (sessionCutByPause && intent.hasExtra(VrLaunchInput.EXTRA_LAUNCH_INPUT_TOKEN)) reopenFor(intent)
    }

    /** Only the tokens are carried over: this screen is exported, so a received intent is not relaunched. */
    private fun reopenFor(launch: Intent) {
        val reopened = Intent(this, DiagnosticXrActivity::class.java)
            .setAction(Intent.ACTION_MAIN)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        for (key in listOf(VrLaunchInput.EXTRA_LAUNCH_INPUT_TOKEN, VrLaunchInput.EXTRA_RETURN_TARGET_TOKEN)) {
            launch.getStringExtra(key)?.let { reopened.putExtra(key, it) }
        }
        finish()
        startActivity(reopened)
    }

    /** The path a waiting flat player knows the current item by, or null when none waits. */
    private fun flatPlayerPath(): String? {
        val target = returnTarget as? VrPanelReturnTarget.Player ?: return null
        return builtSession?.current?.sourcePath ?: target.sourceFilePath
    }

    /** Stored at once: the viewer may never come back to this session, and the film still has to resume. */
    private fun saveReachedPosition(path: String, positionMs: Long, durationMs: Long) {
        if (launchInput.sourceKind == VrLaunchSourceKind.LOCAL_FILE) {
            reachedPositionStore.save(path, positionMs, durationMs)
        }
    }

    private fun maybeStartRenderThread(reason: String) {
        val sessionOver = sessionCutByPause || isFinishing
        if (sessionOver || renderThread != null || !::surfaceView.isInitialized) return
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
        // Read before the player goes away below, and before the flag that tells a film the host is
        // holding from one the viewer paused is cleared.
        reachedPlayback.remember()
        val sessionRuns = renderThread?.isEnding == false
        if (sessionRuns && returnTarget is VrPanelReturnTarget.Player) sessionCutByPause = true
        Timber.d("FMSAND-5930: pause, return waits for resume=%b", sessionCutByPause)
        if (::session.isInitialized) {
            session.onScreenPaused()
            // S1281: no message of the panel may outlive the native session it would draw into.
            panel.detach()
            // S0290 Phase 09: the film lets go of the native Surface before the native side destroys it.
            // The reverse order fails in Surface.setFrameRate and in the codec flush at every exit.
            session.close()
        }
        shutdownRenderThreadSync(PAUSE_SHUTDOWN_TIMEOUT_MS)
    }

    override fun onDestroy() {
        // The same order as in onPause: the film before the native side.
        if (::session.isInitialized) {
            session.dispose()
            panel.release()
        }
        shutdownRenderThreadSync(SHUTDOWN_TIMEOUT_MS)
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
            if (sessionCutByPause) return@runOnUiThread
            if (!isFinishing && !isDestroyed) {
                // S0295 Phase 02 step 02.4: render-thread exit from an OpenXR session that ran to its end (user dismissed via input handler after viewing) is the natural "completed" path. CancelledByUser remains the result for the explicit back-press shortcut in onBackPressedDispatcher above.
                Timber.d("render thread done; returning to panel target")
                returnDispatcher.deliverReturnAndFinish(VrLaunchResult.CompletedNormally)
            }
        }
    }

    private fun onRenderThreadSessionReady() {
        runOnUiThread {
            // A pause that came first has already joined the render thread and let the session go.
            if (!isScreenActive || renderThread == null) return@runOnUiThread
            // S0382 Phase 04: immersive session is ready and the first frame renders now -
            // remove the 2D loading indicator.
            dismissInitialLoadingOverlay()
            sessionReady = true
            Timber.d("FMSAND-5932: VR entry resolves format for %s", session.current?.source?.displayName)
            panel.attach()
            session.onScreenResumed()
            session.startDeferred()
            // After the film, so the strip opens with its real volume and play state. A fresh native
            // session owns an empty HUD texture, so this runs for every media type.
            panel.present()
        }
    }

    private fun onRenderThreadStartFailed(result: DiagnosticXrNativeResult) {
        Timber.w("render thread start failed: $result")
        runOnUiThread {
            // A start the pause interrupted fails as well; the return for it waits for onResume.
            if (sessionCutByPause) return@runOnUiThread
            if (!isFinishing && !isDestroyed) {
                returnDispatcher.deliverReturnAndFinish(VrLaunchResult.Crashed("native_start_failed:$result"))
            }
        }
    }

    private companion object {
        private const val MEDIA_SETTINGS_TAB_INDEX = 1
        const val SHUTDOWN_TIMEOUT_MS = 3_000L

        // S0290 Phase 09: onPause runs on the main thread; keep the join wait shorter than the standard ANR window so re-entry is responsive while still giving the render thread time to release EGL/OpenXR resources.
        const val PAUSE_SHUTDOWN_TIMEOUT_MS = 2_000L
        private const val REQUEST_CODE_HAND_TRACKING = 1001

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
