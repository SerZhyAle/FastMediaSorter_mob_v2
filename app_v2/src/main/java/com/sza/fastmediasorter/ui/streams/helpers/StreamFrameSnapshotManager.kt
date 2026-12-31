package com.sza.fastmediasorter.ui.streams.helpers

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.TextureView
import android.view.ViewGroup
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.sza.fastmediasorter.data.repository.streams.StreamFrameCache
import com.sza.fastmediasorter.domain.streams.StreamFrameIngestor
import com.sza.fastmediasorter.domain.usecase.streams.RecordStreamPlayOutcomeUseCase
import com.sza.fastmediasorter.ui.player.helpers.StreamDataSourceFactoryProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * S0675: captures one current frame per http(s) VIDEO live stream via a short-lived, muted ExoPlayer
 * using an "open -> first frame -> grab -> release" lifecycle. AUDIO and RTSP sources are out of scope
 * (the grid cell falls back to favicon/placeholder), so the engine stays in `src/main` with no
 * flavor-gated RTSP module. Each capture is bounded by [CAPTURE_TIMEOUT_MS]; results land in [cache].
 * The player and its offscreen surface are always torn down in a `finally`, so a hung stream never
 * leaks a decoder session or a graphics buffer.
 *
 * S0933: the frame is captured through a window-attached but off-screen [TextureView] rendered by the
 * muted ExoPlayer, then read via [TextureView.getBitmap] after the first decoded frame. This replaced an
 * offscreen [android.media.ImageReader] surface (S0700): that path threw [UnsupportedOperationException]
 * on a YUV-producing software codec (S0900) and, worse, native-killed the process during decoder/Surface
 * setup on some HW decoders (Samsung Exynos / API36) before any Java callback - uncatchable. A TextureView
 * renders through the normal GPU path, which did NOT native-crash on the S21 device test (2026-06-27); its
 * only prior failure was releasing before the first frame landed, fixed here by awaiting
 * onRenderedFirstFrame before the grab. [hostProvider] supplies the Activity-owned off-screen container
 * the transient capture view is added to; a null host (no streams UI) skips capture and the tile keeps
 * its favicon.
 */
@UnstableApi
class StreamFrameSnapshotManager(
    private val context: Context,
    private val cache: StreamFrameCache,
    private val scope: CoroutineScope,
    private val frameIngestor: StreamFrameIngestor,
    // S0933: window-attached off-screen ViewGroup hosting the transient capture TextureView (an Activity
    // view; null when no streams UI is attached, so capture is skipped and the favicon stays).
    private val hostProvider: () -> ViewGroup? = { null },
    // S1469: current connectivity, asked per request. Defaults to "assume online" so a construction
    // site that does not supply it keeps the pre-S1469 behaviour.
    private val hasNetwork: () -> Boolean = { true },
) {

    /** Invoked on the main thread after a successful capture so the adapter can repaint that url's tile. */
    var onCaptured: (url: String) -> Unit = {}

    /**
     * S0700: invoked on the main thread with the capture outcome for a captureable VIDEO stream - true when
     * a frame was decoded (reachable), false on timeout/error. Lets the grid refresh derive the green/red
     * status from the same decode that produces the thumbnail, instead of a separate reachability probe.
     * Not invoked for a failure that landed with no network (STREAM-BANK 2.8, document 05 section 16).
     */
    var onOutcome: (url: String, ok: Boolean) -> Unit = { _, _ -> }

    /**
     * Maps a stored tile url to the address the capture actually opens; a null answer means "skip the
     * capture calmly" - no player, no outcome write, only the ordinary failure cooldown. Unset keeps the
     * pre-existing behaviour: the stored url opens as-is. The streams grid binds this to the broadcast
     * endpoint walk so a relayed broadcast captures through the same pinned loopback the player reads;
     * the cache and [onCaptured]/[onOutcome] stay keyed by the stored url, so a resolved loopback
     * address never leaks into a repaint key.
     */
    var captureUrlResolver: (suspend (String) -> String?)? = null

    private val semaphore = Semaphore(MAX_CONCURRENT_CAPTURES)
    private val queue = ConcurrentLinkedQueue<String>()

    // Tracks enqueued urls so the same tile is not queued twice while a capture is pending.
    private val pending = HashSet<String>()
    private val inFlight = mutableListOf<Job>()

    // S1169: per-url exponential failure cooldown. A tile whose last capture failed is skipped until
    // its next-eligible time, so a dead visible stream does not re-probe on every incidental rebind.
    private val backoffLock = Any()
    private val nextEligibleAt = HashMap<String, Long>()
    private val consecutiveFailures = HashMap<String, Int>()

    // S1469: true while the sweep is gated by a dead network, so the reason is logged once per offline
    // spell instead of once per visible tile. Only touched from [request], which the grid calls on main.
    private var offlineGateEngaged = false

    /**
     * Enqueue a snapshot for [url]. Already-pending urls are always skipped; a still-fresh cached url is
     * skipped too unless [force] is set (an explicit pull-to-refresh re-captures even a fresh tile). The
     * capture renders into an offscreen surface this manager owns, so a recycled/scrolled cell never
     * aborts or misdirects the result (the adapter keys the repaint on the cached url, not on a View).
     */
    fun request(url: String, force: Boolean = false) {
        // S0700: entry point of the grid-capture flow (offscreen TextureView capture per visible tile).
        // S0700/S0900 (2026-07-03): [CAPTURE_ENABLED] is the kill switch if this crashes again - real
        // capture killed the process natively on-device (Samsung SM-S731B, Android 16) regardless of
        // MAX_CONCURRENT_CAPTURES (tried 2, then 1, identical crash). See [capture]'s layout-settle-delay
        // comment for the current experiment and S0700's 2026-07-03 19:05 audit for the failed attempts.
        if (!CAPTURE_ENABLED || (!force && cache.isFresh(url))) return
        // S1469: with no network every visible tile would still pay a full CAPTURE_TIMEOUT_MS before
        // failing, and the per-url backoff cannot damp that - the refusal arrives to all urls at once.
        // Gate the whole sweep here instead, before any queueing or cooldown bookkeeping.
        if (!hasNetwork()) {
            if (!offlineGateEngaged) {
                offlineGateEngaged = true
                Timber.i("Stream snapshot: no network - capture sweep gated")
            }
            return
        }
        offlineGateEngaged = false
        // S1169: an explicit force (pull-to-refresh) clears the cooldown; otherwise honour it.
        if (force) {
            synchronized(backoffLock) {
                nextEligibleAt.remove(url)
                consecutiveFailures.remove(url)
            }
        } else {
            synchronized(backoffLock) {
                val until = nextEligibleAt[url]
                if (until != null && SystemClock.elapsedRealtime() < until) {
                    return
                }
            }
        }
        synchronized(pending) {
            if (!pending.add(url)) return
        }
        queue.add(url)
        scope.launch { drainOne() }
    }

    // S1169: update the per-url cooldown from a capture outcome - a failure extends the backoff, a
    // success clears it so the tile refreshes normally again.
    private fun recordCaptureOutcome(url: String, ok: Boolean) {
        // S1469: a failure that landed while the device had no network records nothing at all - it falls
        // through both branches, so an outage cannot put a live channel into a dead channel's cooldown.
        val penalise = shouldPenaliseCaptureFailure(ok, hasNetwork())
        synchronized(backoffLock) {
            when {
                ok -> {
                    nextEligibleAt.remove(url)
                    consecutiveFailures.remove(url)
                }
                penalise -> {
                    val count = (consecutiveFailures[url] ?: 0) + 1
                    consecutiveFailures[url] = count
                    nextEligibleAt[url] = SystemClock.elapsedRealtime() + backoffDelayMs(count)
                }
            }
        }
    }

    /** Clear the queue and cancel in-flight captures (leaving GRID / on stop). */
    fun cancelAll() {
        queue.clear()
        synchronized(pending) { pending.clear() }
        synchronized(inFlight) {
            inFlight.forEach { it.cancel() }
            inFlight.clear()
        }
    }

    private suspend fun drainOne() {
        val url = queue.poll() ?: return
        semaphore.withPermit {
            // cancelAll() clears `pending`; if our url is gone, the grid was left/stopped while we were
            // parked on the semaphore - skip the expensive ExoPlayer capture instead of launching it late.
            if (synchronized(pending) { url !in pending }) {
                return@withPermit
            }
            val resolver = captureUrlResolver
            val targetUrl = resolver?.invoke(url)
            if (resolver != null && targetUrl == null) {
                // The broadcast walk found nothing openable for this row: skip calmly - no capture and no
                // outcome write (a trust refusal or a not-yet-on-air relay is not a dead channel), only the
                // ordinary failure cooldown so the row is not re-probed on every refresh tick.
                recordCaptureOutcome(url, ok = false)
                synchronized(pending) { pending.remove(url) }
                Timber.i("Stream snapshot: no openable broadcast address - calm skip: %s", url)
                return@withPermit
            }
            val job = scope.launch {
                val bitmap = capture(url, targetUrl ?: url)
                recordCaptureOutcome(url, bitmap != null)
                withContext(Dispatchers.Main) {
                    if (bitmap != null) onCaptured(url)
                    // STREAM-BANK 2.8: a capture that failed after the transport was lost says nothing about the
                    // channel, so the status bullet is not told.
                    if (RecordStreamPlayOutcomeUseCase.isProbeResultWritable(bitmap != null, hasNetwork())) {
                        onOutcome(url, bitmap != null)
                    }
                }
            }
            synchronized(inFlight) { inFlight.add(job) }
            try {
                job.join()
            } finally {
                synchronized(inFlight) { inFlight.remove(job) }
                synchronized(pending) { pending.remove(url) }
            }
        }
    }

    /**
     * Open [url] in a minimal muted ExoPlayer rendering into a transient off-screen [TextureView] added to
     * the [hostProvider] container, await the first decoded frame (or time out), grab it via
     * [TextureView.getBitmap], cache it, and release. Returns the bitmap, or null on no-host/timeout/error.
     * Everything runs on the main looper: ExoPlayer, the view add/remove, and the getBitmap grab.
     *
     * [targetUrl] is the address the player opens; [url] stays the cache and callback key (the stored row
     * address), so a broadcast capture that goes through a resolved loopback address still repaints the
     * right tile.
     */
    suspend fun capture(url: String, targetUrl: String = url): Bitmap? = withContext(Dispatchers.Main) {
        val host = hostProvider()
        if (host == null) {
            Timber.i("Stream snapshot: no capture host - favicon fallback: %s", url)
            return@withContext null
        }
        var player: ExoPlayer? = null
        var textureView: TextureView? = null
        // true once the first frame is rendered, false on a player error; a timeout leaves it uncompleted.
        val firstFrame = CompletableDeferred<Boolean>()
        try {
            val tv = TextureView(host.context).apply {
                layoutParams = ViewGroup.LayoutParams(CAPTURE_WIDTH_PX, CAPTURE_HEIGHT_PX)
                // Kept drawn (so the SurfaceTexture receives frames) but pushed off the visible viewport.
                translationX = OFFSCREEN_TRANSLATION_PX
            }
            textureView = tv
            host.addView(tv)

            // Smaller live buffer than the full-screen stream player: a snapshot only needs the first
            // decoded frame, so a long backlog just wastes RAM/network on a budget device.
            val loadControl = DefaultLoadControl.Builder()
                .setBufferDurationsMs(2_000, 8_000, 1_000, 1_000)
                .setPrioritizeTimeOverSizeThresholds(true)
                .build()
            val dataSourceFactory = StreamDataSourceFactoryProvider.create(context)
            val built = ExoPlayer.Builder(context)
                .setLoadControl(loadControl)
                .setRenderersFactory(softwareDecodeRenderersFactory(context))
                .setMediaSourceFactory(DefaultMediaSourceFactory(context).setDataSourceFactory(dataSourceFactory))
                .build()
            player = built
            built.volume = 0f
            built.setVideoTextureView(tv)
            built.addListener(object : Player.Listener {
                override fun onRenderedFirstFrame() {
                    if (!firstFrame.isCompleted) firstFrame.complete(true)
                }

                override fun onPlayerError(error: PlaybackException) {
                    Timber.w(error, "Stream snapshot error - falling back to favicon: %s", url)
                    if (!firstFrame.isCompleted) firstFrame.complete(false)
                }
            })
            val liveConfiguration = MediaItem.LiveConfiguration.Builder()
                .setTargetOffsetMs(10_000)
                .setMinOffsetMs(4_000)
                .setMaxOffsetMs(20_000)
                .setMaxPlaybackSpeed(1.02f)
                .build()
            built.setMediaItem(
                MediaItem.Builder().setUri(targetUrl).setLiveConfiguration(liveConfiguration).build(),
            )
            built.prepare()
            built.playWhenReady = true

            val rendered = withTimeoutOrNull(CAPTURE_TIMEOUT_MS) { firstFrame.await() }
            if (rendered != true) {
                Timber.i("Stream snapshot timed out or produced no frame: %s", url)
                return@withContext null
            }
            captureAndIngest(url, tv)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            Timber.w(t, "Stream snapshot failed: %s", url)
            null
        } finally {
            // S0700/S0933 release contract: detach the video output before releasing the player, then
            // release the player and remove the transient view so no decoder session or view leaks.
            player?.setVideoTextureView(null)
            player?.release()
            textureView?.let { host.removeView(it) }
        }
    }

    private suspend fun captureAndIngest(url: String, textureView: TextureView): Bitmap? {
        val bitmap = textureView.getBitmap(CAPTURE_WIDTH_PX, CAPTURE_HEIGHT_PX)?.let(::cropDecoderPadding)
        if (bitmap == null) {
            Timber.i("Stream snapshot TextureView returned no bitmap: %s", url)
            return null
        }
        return if (frameIngestor.ingest(url, bitmap)) bitmap else null
    }

    // FMSAND-5846 (STRMOB-0495): stretch the picture back over the columns occupied by decoder row padding.
    private fun cropDecoderPadding(frame: Bitmap): Bitmap {
        val width = unpaddedFrameWidth(frame.width, frame.height, frame::getPixel)
        if (width == frame.width) return frame
        val picture = Bitmap.createBitmap(frame, 0, 0, width, frame.height)
        var scaled: Bitmap? = null
        try {
            scaled = Bitmap.createScaledBitmap(picture, frame.width, frame.height, true)
            return scaled
        } finally {
            if (picture !== frame && picture !== scaled) picture.recycle()
            if (scaled != null && scaled !== frame) frame.recycle()
        }
    }

    private companion object {
        // S0933: gates all grid frame capture. Re-enabled with the TextureView path (see class KDoc) - the
        // offscreen-ImageReader engine native-killed the process on some HW decoders (S0700), which a Java
        // guard could not catch. A null [hostProvider] still skips capture, so it is a no-op without UI.
        const val CAPTURE_ENABLED = true

        // S0700: live HLS on a software decoder needs well over the old 6 s to fetch the manifest, pull a
        // segment, decode and render the first frame; 6 s timed out before any thumbnail appeared.
        const val CAPTURE_TIMEOUT_MS = 12_000L

        // One capture at a time keeps a single transient TextureView in the host and one live decoder
        // session during the grid's initial sweep.
        const val MAX_CONCURRENT_CAPTURES = 1

        // Thumbnail capture size (16:9). The decoder scales into the TextureView; the grid tile is
        // ~518x291 px on the test device, so this matches without over-allocating full-frame buffers.
        const val CAPTURE_WIDTH_PX = 640
        const val CAPTURE_HEIGHT_PX = 360

        // S0933: the capture TextureView stays drawn (SurfaceTexture keeps receiving frames) but is pushed
        // far off the visible viewport so it never appears over the grid.
        const val OFFSCREEN_TRANSLATION_PX = -10_000f
    }
}

// S1169: exponential backoff for a url's repeated capture failures. failures 1/2/3 -> 60s/120s/240s,
// clamped at BACKOFF_CAP_MS (5 min). BACKOFF_MAX_SHIFT caps the shift so the Long never overflows.
internal fun backoffDelayMs(consecutiveFailures: Int): Long {
    if (consecutiveFailures <= 0) return 0L
    val shift = (consecutiveFailures - 1).coerceAtMost(BACKOFF_MAX_SHIFT)
    return (BACKOFF_BASE_MS shl shift).coerceAtMost(BACKOFF_CAP_MS)
}

/**
 * S1469: whether a finished capture should extend this url's cooldown. Only a failure that happened
 * while the device actually had a network says anything about the url - during an outage every url
 * fails at once, and counting that would leave live channels serving a dead channel's five-minute
 * cooldown for a cause that was never theirs.
 *
 * S1509: the attribution half of that rule now lives in [RecordStreamPlayOutcomeUseCase], which the
 * terminal failure dialog reads too; this function keeps only the "a success is never a penalty" half.
 */
internal fun shouldPenaliseCaptureFailure(ok: Boolean, hasNetwork: Boolean): Boolean =
    !ok && RecordStreamPlayOutcomeUseCase.isChannelAttributableFailure(hasNetwork)

private const val BACKOFF_BASE_MS = 60_000L
private const val BACKOFF_CAP_MS = 300_000L
private const val BACKOFF_MAX_SHIFT = 20

/**
 * S1125: renderers factory that decodes video in software for the headless grabber, so a one-frame grab
 * never occupies the hardware decode-surface pool the real player needs (strategic goal 2) and stays off
 * the fragile hardware decoders that native-crashed historically (S0700/S0900). The selector sorts
 * software-only MediaCodec decoders first rather than filtering, so a codec with no software decoder still
 * captures (hardware tail); decoder fallback retries the next candidate if the preferred one fails to init.
 */
@UnstableApi
private fun softwareDecodeRenderersFactory(context: Context): DefaultRenderersFactory =
    DefaultRenderersFactory(context)
        .setEnableDecoderFallback(true)
        .setMediaCodecSelector { mimeType, requiresSecureDecoder, requiresTunnelingDecoder ->
            MediaCodecSelector.DEFAULT
                .getDecoderInfos(mimeType, requiresSecureDecoder, requiresTunnelingDecoder)
                .sortedByDescending { it.softwareOnly }
        }

/**
 * FMSAND-5846 (STRMOB-0495): width of the picture inside a grabbed frame. A software decoder can hand the
 * TextureView its whole row stride, and the unwritten columns on the right are all-zero YUV, which paints
 * as solid green. Only an unbroken run of that colour from the right edge counts; a run wider than
 * [PADDING_MAX_DIVISOR] allows is taken as real picture and left alone.
 */
internal fun unpaddedFrameWidth(width: Int, height: Int, pixelAt: (x: Int, y: Int) -> Int): Int {
    if (width <= 0 || height <= 0) return width
    val maxPadding = width / PADDING_MAX_DIVISOR
    var padding = 0
    while (padding <= maxPadding && isPaddingColumn(width - 1 - padding, height, pixelAt)) {
        padding++
    }
    // One extra column drops the green-tinted seam the scaling filter leaves next to the padding.
    return if (padding == 0 || padding > maxPadding) width else width - padding - 1
}

private fun isPaddingColumn(x: Int, height: Int, pixelAt: (x: Int, y: Int) -> Int): Boolean {
    for (y in 0 until height step PADDING_ROW_STEP) {
        if (!isZeroYuvGreen(pixelAt(x, y))) return false
    }
    return true
}

private fun isZeroYuvGreen(argb: Int): Boolean =
    (argb shr RED_SHIFT and CHANNEL_MASK) <= PADDING_MAX_RED_BLUE &&
        (argb shr GREEN_SHIFT and CHANNEL_MASK) in PADDING_GREEN_MIN..PADDING_GREEN_MAX &&
        (argb and CHANNEL_MASK) <= PADDING_MAX_RED_BLUE

private const val RED_SHIFT = 16
private const val GREEN_SHIFT = 8
private const val CHANNEL_MASK = 0xFF
private const val PADDING_GREEN_MIN = 125
private const val PADDING_GREEN_MAX = 145
private const val PADDING_MAX_RED_BLUE = 12

// A narrow picture in a wide decoder stride leaves far more than a few columns: 110 of 640 on a Galaxy S21+.
private const val PADDING_MAX_DIVISOR = 4
private const val PADDING_ROW_STEP = 8
