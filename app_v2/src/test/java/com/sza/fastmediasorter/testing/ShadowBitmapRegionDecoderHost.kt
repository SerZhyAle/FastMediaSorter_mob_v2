package com.sza.fastmediasorter.testing

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
import java.io.File
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.InputStream

/**
 * Stands in for Robolectric 4.16.1's region-decoder shadow, which kept the capture crops
 * (`CapturedPhotoAspectCropper`) from ever rewriting a photo in a JVM test; production code stays unchanged,
 * as with [ShadowAtomicFile]. Wired per test with `@Config(shadows = [..])`.
 *
 * - Its `decodeRegion` reads `options.inPreferredConfig` without a null check, while the platform takes null
 *   options as "the defaults" - exactly what both crops pass, so every crop died in a swallowed NPE.
 * - Its `newInstance(String, Boolean)` opens the file for the size probe and never closes it. The platform
 *   method closes its stream; a Windows host cannot rename a file that is still open, so the swap in
 *   `InPlaceFileReplacer` failed there and the crop kept the uncropped shot.
 *
 * Self-contained rather than a subclass: Kotlin refuses a static `newInstance(String, Boolean)` that hides
 * the built-in one. Like the built-in, a decoded region is a blank bitmap of the asked size - the crops'
 * tests judge geometry and tags, never pixels.
 */
@Implements(BitmapRegionDecoder::class)
class ShadowBitmapRegionDecoderHost {

    private var imageWidth = 0
    private var imageHeight = 0

    @Implementation
    fun getWidth(): Int = imageWidth

    @Implementation
    fun getHeight(): Int = imageHeight

    @Implementation
    fun decodeRegion(rect: Rect, options: BitmapFactory.Options?): Bitmap =
        Bitmap.createBitmap(rect.width(), rect.height(), options?.inPreferredConfig ?: Bitmap.Config.ARGB_8888)

    // Robolectric matches these static overloads by name and parameter types, so each keeps the platform's
    // isShareable even though an in-memory stand-in has nothing to share.
    @Suppress("UnusedParameter")
    companion object {
        @JvmStatic
        @Implementation
        fun newInstance(pathName: String, isShareable: Boolean): BitmapRegionDecoder =
            fromBytes(File(pathName).readBytes())

        @JvmStatic
        @Implementation
        fun newInstance(stream: InputStream, isShareable: Boolean): BitmapRegionDecoder =
            fromBytes(stream.readBytes())

        @JvmStatic
        @Implementation
        fun newInstance(data: ByteArray, offset: Int, length: Int, isShareable: Boolean): BitmapRegionDecoder =
            fromBytes(data.copyOfRange(offset, offset + length))

        // The descriptor belongs to the caller, so the stream over it is read and deliberately left open.
        @JvmStatic
        @Implementation
        fun newInstance(fd: FileDescriptor, isShareable: Boolean): BitmapRegionDecoder =
            fromBytes(FileInputStream(fd).readBytes())

        private fun fromBytes(bytes: ByteArray): BitmapRegionDecoder {
            val decoder = ReflectionHelpers.callConstructor(
                BitmapRegionDecoder::class.java,
                // Long::class.java is the primitive long the private constructor declares.
                ClassParameter.from(Long::class.java, 0L),
            )
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            Shadow.extract<ShadowBitmapRegionDecoderHost>(decoder).apply {
                imageWidth = bounds.outWidth.coerceAtLeast(0)
                imageHeight = bounds.outHeight.coerceAtLeast(0)
            }
            return decoder
        }
    }
}
