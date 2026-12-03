package com.sza.fastmediasorter.util.image

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.RectF
import androidx.exifinterface.media.ExifInterface
import timber.log.Timber
import java.io.File
import java.io.IOException

/**
 * `BitmapFactory` and `BitmapRegionDecoder` return the stored pixels and ignore EXIF `Orientation`, so
 * an edit turns them the way the viewer shows them before it changes anything.
 */
object UprightOrientation {

    private const val CENTER = 0.5f

    /** The turn from stored pixels to the picture the user sees; identity when there is none to apply. */
    fun matrixOf(file: File): Matrix {
        val matrix = Matrix()
        try {
            val exif = ExifInterface(file.path)
            if (exif.isFlipped) matrix.postScale(-1f, 1f)
            matrix.postRotate(exif.rotationDegrees.toFloat())
        } catch (e: IOException) {
            Timber.w(e, "Failed to read the orientation of %s", file.path)
        }
        return matrix
    }

    /** Decodes [file] at full size, upright. */
    fun decode(file: File): Bitmap {
        val options = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
        val stored = BitmapFactory.decodeFile(file.path, options) ?: throw IOException("Failed to decode image")
        return apply(stored, matrixOf(file))
    }

    /** Returns [bitmap] turned by [matrix]; recycles the source when a new bitmap was needed. */
    fun apply(bitmap: Bitmap, matrix: Matrix): Bitmap {
        if (matrix.isIdentity) return bitmap
        try {
            return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        } finally {
            bitmap.recycle()
        }
    }

    /** Maps [displayed], a 0..1 rectangle over the upright picture, to the same area of the stored pixels. */
    fun toStored(displayed: RectF, matrix: Matrix): RectF {
        val aroundCenter = Matrix(matrix).apply {
            preTranslate(-CENTER, -CENTER)
            postTranslate(CENTER, CENTER)
        }
        val inverse = Matrix().also(aroundCenter::invert)
        return RectF().also { inverse.mapRect(it, displayed) }
    }
}
