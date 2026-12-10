package com.sza.fastmediasorter.ui.player.helpers

import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import android.net.Uri
import com.sza.fastmediasorter.domain.usecase.MergeDrawOverlayUseCase
import com.sza.fastmediasorter.util.image.ImageMetadata
import com.sza.fastmediasorter.util.image.UprightOrientation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.Collections
import java.util.WeakHashMap

/**
 * Chooses the pixels the draw editor composes onto: the source's own, never the screen-sized bitmap the
 * viewer shows.
 *
 * The source is copied once per draw session before anything is written, so a second save in the same
 * session draws the strokes on the untouched picture and not on its own earlier output.
 */
class DrawSaveCompositor(
    private val context: Context,
    private val mergeDrawOverlayUseCase: MergeDrawOverlayUseCase,
) {

    /** The picture of one draw [session]: where it is stored and what the viewer currently shows of it. */
    class Source(val session: Int, val path: String, val displayed: Bitmap)

    /** [isFullResolution] false means writing [bytes] over the source would lose pixels. */
    class MergedDrawing(val bytes: ByteArray, val width: Int, val height: Int, val isFullResolution: Boolean)

    class Base(val bitmap: Bitmap, val isFullResolution: Boolean, private val isOwned: Boolean) {
        fun release() {
            if (isOwned) bitmap.recycle()
        }
    }

    private val mutex = Mutex()

    // Bitmaps the crop tool produced, each with whether it came from full-resolution pixels.
    private val croppedImages: MutableMap<Bitmap, Boolean> = Collections.synchronizedMap(WeakHashMap())
    private var stagedSession: Int? = null
    private val stagedSource by lazy { File(context.cacheDir, "draw_base_${System.identityHashCode(this)}") }

    /** A crop result replaces the source picture for as long as it is the one on screen. */
    fun markCropped(bitmap: Bitmap, isFullResolution: Boolean) {
        croppedImages[bitmap] = isFullResolution
    }

    /** Drops the staged copy of the source once the editor is closed. */
    fun discardSource() {
        stagedSession = null
        if (stagedSource.exists() && !stagedSource.delete()) Timber.w("draw base: staged copy not deleted")
    }

    /** The caller releases the returned base. */
    suspend fun baseFor(source: Source): Base {
        croppedImages[source.displayed]?.let { return Base(source.displayed, it, isOwned = false) }
        val decoded = mutex.withLock { withContext(Dispatchers.IO) { decodeSource(source) } }
        return if (decoded != null) {
            Base(decoded, isFullResolution = true, isOwned = true)
        } else {
            Base(source.displayed, isFullResolution = false, isOwned = false)
        }
    }

    /** @param imageOnOverlay where the picture lies on the draw canvas; empty means it fills the canvas. */
    suspend fun compose(
        source: Source,
        overlay: Bitmap,
        imageOnOverlay: RectF,
        outputFormat: Bitmap.CompressFormat,
        metadata: ImageMetadata,
    ): Result<MergedDrawing> {
        val base = baseFor(source)
        val placement = imageOnOverlay.takeIf { it.width() > 0f && it.height() > 0f }
            ?: RectF(0f, 0f, overlay.width.toFloat(), overlay.height.toFloat())
        return try {
            val width = base.bitmap.width
            val height = base.bitmap.height
            mergeDrawOverlayUseCase.execute(
                baseBitmap = base.bitmap,
                overlayBitmap = overlay,
                outputFormat = outputFormat,
                metadata = metadata,
                imageOnOverlay = placement,
            ).map { MergedDrawing(it, width, height, base.isFullResolution) }
        } finally {
            base.release()
        }
    }

    private fun decodeSource(source: Source): Bitmap? = try {
        if (source.session != stagedSession || !stagedSource.exists()) stage(source)
        if (source.session == stagedSession) UprightOrientation.decode(stagedSource) else null
    } catch (e: IOException) {
        Timber.w(e, "draw base: full-size decode failed")
        null
    } catch (e: SecurityException) {
        Timber.w(e, "draw base: source not readable")
        null
    } catch (e: OutOfMemoryError) {
        Timber.w(e, "draw base: not enough memory for the full-size picture")
        null
    }

    private fun stage(source: Source) {
        stagedSession = null
        val input = openSource(source.path) ?: return
        input.use { from -> stagedSource.outputStream().use { from.copyTo(it) } }
        stagedSession = source.session
    }

    // A network source is never overwritten, so it is not downloaded for this.
    private fun openSource(path: String): InputStream? = when {
        path.startsWith("content://") -> context.contentResolver.openInputStream(Uri.parse(path))
        path.startsWith("/") -> File(path).inputStream()
        path.startsWith("file://") -> File(path.removePrefix("file://")).inputStream()
        else -> null
    }
}
