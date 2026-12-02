package com.sza.fastmediasorter.widget

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import timber.log.Timber
import java.io.IOException

/**
 * A home-widget picture decoded in OUR process and handed to the launcher as pixels.
 *
 * `RemoteViews.setImageViewUri` makes the launcher open the URI itself, under its own uid. A
 * `content://media` row without a grant, or a file inside this app's private `filesDir` (where the
 * thumbnail cache lives), fails there with a SecurityException and the whole widget reads "Can't load
 * widget" - while any probe run in this process says the picture is readable. A bitmap travels inside
 * the `RemoteViews` and needs no access on the launcher's side.
 */
object WidgetPictureBitmap {

    /** Keeps the bitmap well below the `RemoteViews` memory ceiling of small screens. */
    const val MAX_SIDE_PX = 640

    private const val ROTATE_90_DEGREES = 90f
    private const val ROTATE_180_DEGREES = 180f
    private const val ROTATE_270_DEGREES = 270f

    /** The picture as an upright bitmap whose longer side is at most [maxSidePx], else null. */
    fun loadOrNull(context: Context, raw: String, maxSidePx: Int = MAX_SIDE_PX): Bitmap? {
        val uri = raw.takeIf { it.isNotBlank() }
            ?.let { Uri.parse(it) }
            ?.takeIf { it.scheme == ContentResolver.SCHEME_FILE || it.scheme == ContentResolver.SCHEME_CONTENT }
        return uri?.let { decode(context.contentResolver, it, maxSidePx) }
    }

    /**
     * Power-of-two `inSampleSize` that keeps the decoded longer side at or above [maxSidePx], so the
     * final scale in [fit] only ever shrinks.
     */
    internal fun sampleSizeFor(width: Int, height: Int, maxSidePx: Int): Int {
        val longer = maxOf(width, height)
        var sample = 1
        while (longer / (sample * 2) >= maxSidePx) {
            sample *= 2
        }
        return sample
    }

    private fun decode(resolver: ContentResolver, uri: Uri, maxSidePx: Int): Bitmap? = try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            null
        } else {
            val options = BitmapFactory.Options().apply {
                inSampleSize = sampleSizeFor(bounds.outWidth, bounds.outHeight, maxSidePx)
            }
            resolver.openInputStream(uri)
                ?.use { BitmapFactory.decodeStream(it, null, options) }
                ?.let { fit(it, rotationDegrees(resolver, uri), maxSidePx) }
        }
    } catch (e: IOException) {
        Timber.w(e, "Widget picture cannot be decoded, the placeholder stands in")
        null
    } catch (e: SecurityException) {
        Timber.w(e, "Widget picture cannot be decoded, the placeholder stands in")
        null
    }

    private fun rotationDegrees(resolver: ContentResolver, uri: Uri): Float {
        val orientation = resolver.openInputStream(uri)?.use {
            ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        } ?: ExifInterface.ORIENTATION_NORMAL
        return when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> ROTATE_90_DEGREES
            ExifInterface.ORIENTATION_ROTATE_180 -> ROTATE_180_DEGREES
            ExifInterface.ORIENTATION_ROTATE_270 -> ROTATE_270_DEGREES
            else -> 0f
        }
    }

    private fun fit(source: Bitmap, rotationDegrees: Float, maxSidePx: Int): Bitmap {
        val longer = maxOf(source.width, source.height)
        val scale = if (longer > maxSidePx) maxSidePx.toFloat() / longer else 1f
        if (rotationDegrees == 0f && scale == 1f) {
            return source
        }
        val matrix = Matrix().apply {
            postRotate(rotationDegrees)
            postScale(scale, scale)
        }
        val transformed = Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
        if (transformed !== source) {
            source.recycle()
        }
        return transformed
    }
}
