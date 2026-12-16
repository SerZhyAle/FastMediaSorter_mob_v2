package com.sza.fastmediasorter.ui.xr.browse

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.bumptech.glide.Glide
import com.sza.fastmediasorter.core.xr.runtime.DiagnosticXrRuntime
import com.sza.fastmediasorter.ui.player.StereoDetector
import com.sza.fastmediasorter.ui.player.helpers.PrefetchLoadControlFactory
import com.sza.fastmediasorter.ui.xr.helpers.ProjectionType
import com.sza.fastmediasorter.ui.xr.helpers.StereoLayout
import com.sza.fastmediasorter.ui.xr.helpers.VrStereoConfigResolver
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import javax.inject.Inject

/**
 * Owns in-process playback of the item selected in the immersive browser onto the main media quad,
 * mirroring [com.sza.fastmediasorter.ui.xr.DiagnosticXrActivity]'s proven decode/ExoPlayer approach
 * but self-contained so the diagnostic host stays untouched (S0773 ADR-1). One owner per ExoPlayer;
 * [stop] releases the player and surface deterministically.
 */
class ImmersiveBrowsePlaybackController @Inject constructor(
    @ApplicationContext private val context: Context,
    private val runtime: DiagnosticXrRuntime,
    stereoDetector: StereoDetector,
) {

    private var exoPlayer: ExoPlayer? = null
    private var currentDisplayName: String = ""

    var onPlaybackError: ((String) -> Unit)? = null

    // S1640: held as a field rather than passed as an anonymous expression, so the registration has an
    // addressee to remove in stop(). The listener never outlived the player it was added to, but a
    // registration the check cannot see paired is a form the check stops seeing anywhere.
    private val playerListener = object : Player.Listener {
        override fun onPlayerError(error: PlaybackException) {
            Timber.e(error, "ImmersiveBrowsePlaybackController: playback error %s", error.errorCodeName)
            onPlaybackError?.invoke(currentDisplayName)
        }
    }

    @Volatile private var reusableBuffer: ByteBuffer? = null

    // S1222: the browser used to classify stereo for the grid badge only, so every file opened here
    // rendered on the default flat mono quad. Same resolver DiagnosticXrActivity uses, so both entry
    // points agree on projection/layout for one filename.
    private val stereoConfigResolver = VrStereoConfigResolver(stereoDetector)

    fun isPlaying(): Boolean = exoPlayer?.isPlaying == true

    /** Pauses active playback and returns true only when playback was actually running. */
    fun pause(): Boolean {
        val player = exoPlayer
        val wasPlaying = player != null && player.isPlaying
        if (wasPlaying) {
            player.pause()
        }
        return wasPlaying
    }

    fun resume() {
        exoPlayer?.play()
    }

    fun togglePlayPause(): Boolean {
        val player = exoPlayer ?: return false
        val willPlay = !player.isPlaying
        if (willPlay) {
            player.play()
        } else {
            player.pause()
        }
        return willPlay
    }

    /**
     * Decodes an image from a local file or content:// URI within the heap budget and pushes it to
     * the main quad. [displayName] is the grid cell label, so the render config resolves from the
     * same string the badge used.
     */
    suspend fun playImage(uri: Uri, displayName: String): Boolean {
        stop()
        currentDisplayName = displayName
        runtime.setVideoSurfaceEnabled(false)
        applyRenderConfig(displayName)
        val bitmap = decodeImageWithinBudget(uri, displayName)
        val bytes = bitmap?.let(::copyToRgba)
        if (bytes != null && bitmap != null) {
            runtime.queueFrame(bytes, bitmap.width, bitmap.height)
        } else {
            Timber.w("ImmersiveBrowsePlaybackController: decode failed for %s", displayName)
        }
        if (bitmap != null) {
            returnToPool(bitmap)
        }
        return bytes != null
    }

    /**
     * Starts video playback on the native video surface. [displayName] is the grid cell label, so
     * the render config resolves from the same string the badge used. Returns success.
     */
    fun playVideo(uri: Uri, displayName: String): Boolean {
        stop()
        val surface = if (isSupportedVideoScheme(uri.scheme)) runtime.getVideoSurface() else null
        if (surface == null) {
            Timber.w("ImmersiveBrowsePlaybackController: video unavailable scheme=%s", uri.scheme)
            return false
        }
        currentDisplayName = displayName
        applyRenderConfig(displayName)
        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()
        // S1113: apply the S0772 heap-bounded LoadControl (default LoadControl over-buffers 7K on
        // the 512 MB-heap headset and stalls). Matches the flat player + DiagnosticXrActivity.
        val vrPlayer = ExoPlayer.Builder(context)
            .setLoadControl(PrefetchLoadControlFactory.build(plan = null, tag = "vr-browse"))
            .setAudioAttributes(audioAttributes, true)
            .build()
        exoPlayer = vrPlayer.apply {
            setVideoSurface(surface)
            repeatMode = Player.REPEAT_MODE_ALL
            addListener(playerListener)
            playWhenReady = true
            setMediaItem(MediaItem.fromUri(uri))
            prepare()
        }
        runtime.setVideoSurfaceEnabled(true)
        return true
    }

    /** Releases ExoPlayer + native video surface (S0773 audit: one owner, deterministic teardown). */
    fun stop() {
        runtime.setVideoSurfaceEnabled(false)
        exoPlayer?.apply {
            clearVideoSurface()
            stop()
            removeListener(playerListener)
            release()
        }
        exoPlayer = null
        currentDisplayName = ""
        // S1222: a 360/180 projection binds the sphere or hemisphere VAO (xr_session.cpp), so leaving
        // it applied would drop the browse grid inside a sphere carrying the last frame. Flat mono is
        // the state the grid was authored against.
        runtime.setRenderConfig(ProjectionType.FLAT.value, StereoLayout.MONO.value)
    }

    private fun isSupportedVideoScheme(scheme: String?): Boolean = when (scheme?.lowercase()) {
        null, SCHEME_FILE, SCHEME_CONTENT, SCHEME_HTTP, SCHEME_HTTPS -> true
        else -> false
    }

    private fun applyRenderConfig(displayName: String) {
        val config = stereoConfigResolver.resolve(displayName)
        runtime.setRenderConfig(config.projection.value, config.layout.value)
    }

    private suspend fun decodeImageWithinBudget(uri: Uri, displayName: String): Bitmap? =
        withContext(Dispatchers.IO) {
            when (uri.scheme?.lowercase()) {
                SCHEME_CONTENT -> decodeContentUriWithinBudget(uri, displayName)
                null, SCHEME_FILE -> uri.path?.let { decodeFileWithinBudget(File(it)) }
                else -> null
            }
        }

    private fun decodeFileWithinBudget(file: File): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val decoded = if (bounds.outWidth > 0 && bounds.outHeight > 0) {
            val opts = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inSampleSize = pickSampleSize(bounds.outWidth, bounds.outHeight)
            }
            runCatching { BitmapFactory.decodeFile(file.absolutePath, opts) }
                .onFailure { Timber.w(it, "ImmersiveBrowsePlaybackController: decode threw for %s", file.name) }
                .getOrNull()
        } else {
            null
        }
        return decoded
    }

    private fun decodeContentUriWithinBudget(uri: Uri, displayName: String): Bitmap? {
        val bounds = readContentBounds(uri, displayName)
        val decoded = if (bounds != null) {
            val opts = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inSampleSize = pickSampleSize(bounds.outWidth, bounds.outHeight)
            }
            decodeContentStream(uri, displayName, opts)
        } else {
            null
        }
        return decoded
    }

    private fun readContentBounds(uri: Uri, displayName: String): BitmapFactory.Options? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val opened = try {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, bounds)
            } != null || bounds.outWidth > 0
        } catch (e: IOException) {
            Timber.w(e, "ImmersiveBrowsePlaybackController: bounds open failed for %s", displayName)
            false
        } catch (e: SecurityException) {
            Timber.w(e, "ImmersiveBrowsePlaybackController: permission denied for %s", displayName)
            false
        }
        return if (opened && bounds.outWidth > 0 && bounds.outHeight > 0) bounds else null
    }

    private fun decodeContentStream(
        uri: Uri,
        displayName: String,
        opts: BitmapFactory.Options,
    ): Bitmap? {
        return try {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, opts)
            }
        } catch (e: IOException) {
            Timber.w(e, "ImmersiveBrowsePlaybackController: stream decode failed for %s", displayName)
            null
        } catch (e: SecurityException) {
            Timber.w(e, "ImmersiveBrowsePlaybackController: stream permission denied for %s", displayName)
            null
        }
    }

    // Smallest power-of-2 sample that keeps the ARGB_8888 footprint within MAX_DECODE_BYTES (S0772 OOM).
    private fun pickSampleSize(width: Int, height: Int): Int {
        var sample = 1
        while (sample < MAX_SAMPLE) {
            val bytes = (width / sample).toLong() * (height / sample).toLong() * RGBA_BYTES_PER_PIXEL
            if (bytes <= MAX_DECODE_BYTES) return sample
            sample *= 2
        }
        return sample
    }

    // Direct-buffer intermediate: heap ByteBuffer.wrap yielded all-zero pixels on-device (S0960).
    private fun copyToRgba(bitmap: Bitmap): ByteArray? {
        val size = bitmap.width * bitmap.height * RGBA_BYTES_PER_PIXEL
        val buffer = reusableBuffer?.takeIf { it.capacity() >= size }?.apply { clear() }
            ?: ByteBuffer.allocateDirect(size).also { reusableBuffer = it }
        bitmap.copyPixelsToBuffer(buffer)
        buffer.rewind()
        return runCatching {
            val bytes = ByteArray(buffer.remaining())
            buffer.get(bytes)
            bytes
        }.getOrElse {
            Timber.e(it, "ImmersiveBrowsePlaybackController: RGBA copy degraded (%d bytes)", size)
            null
        }
    }

    private fun returnToPool(bitmap: Bitmap) {
        runCatching { Glide.get(context).bitmapPool.put(bitmap) }
            .onFailure { bitmap.recycle() }
    }

    private companion object {
        const val RGBA_BYTES_PER_PIXEL = 4
        const val MAX_DECODE_BYTES = 96L * 1024L * 1024L
        const val MAX_SAMPLE = 8
        const val SCHEME_FILE = "file"
        const val SCHEME_CONTENT = "content"
        const val SCHEME_HTTP = "http"
        const val SCHEME_HTTPS = "https"
    }
}
