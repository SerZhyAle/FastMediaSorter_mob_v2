package com.sza.fastmediasorter.domain.usecase

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import com.sza.fastmediasorter.util.image.ImageMetadata
import com.sza.fastmediasorter.util.image.ImageMetadataWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import javax.inject.Inject

/**
 * Merges a transparent draw overlay bitmap onto a base image bitmap (S0107).
 *
 * Pure in-memory transformation - no file I/O.
 * The caller is responsible for writing the returned bytes to the appropriate DataSource.
 */
class MergeDrawOverlayUseCase @Inject constructor() {

    /**
     * Composites [overlayBitmap] onto [baseBitmap] and compresses the result.
     *
     * @param baseBitmap     Source image (read-only; a mutable ARGB_8888 copy is created internally).
     * @param overlayBitmap  Transparent draw layer produced by DrawCanvasView.
     * @param outputFormat   JPEG or PNG; caller selects based on original file extension.
     * @param quality        Compression quality (0–100, ignored for PNG).
     * @param metadata       Metadata of the photo drawn on, carried into the result.
     * @param imageOnOverlay Where the base image lies in overlay coordinates; that area is stretched over the
     *                       whole base, which may be many times larger. Null draws the overlay as it is.
     * @return               Compressed bytes on success, or failure with the caught exception.
     */
    suspend fun execute(
        baseBitmap: Bitmap,
        overlayBitmap: Bitmap,
        outputFormat: Bitmap.CompressFormat,
        quality: Int = 95,
        metadata: ImageMetadata = ImageMetadata.EMPTY,
        imageOnOverlay: RectF? = null,
    ): Result<ByteArray> = withContext(Dispatchers.IO) {
        runCatching {
            // 1. Mutable ARGB_8888 copy of base image
            val merged = baseBitmap.copy(Bitmap.Config.ARGB_8888, true)
            try {
                // 2. Composite overlay on top
                val canvas = Canvas(merged)
                if (imageOnOverlay == null) {
                    canvas.drawBitmap(overlayBitmap, 0f, 0f, null)
                } else {
                    val wholeBase = RectF(0f, 0f, baseBitmap.width.toFloat(), baseBitmap.height.toFloat())
                    val toBase = Matrix()
                    toBase.setRectToRect(imageOnOverlay, wholeBase, Matrix.ScaleToFit.FILL)
                    canvas.drawBitmap(overlayBitmap, toBase, Paint(Paint.FILTER_BITMAP_FLAG))
                }

                // 3. Compress to bytes. The in-place save writes these bytes over the original photo, so a
                // failed or empty encode must fail here rather than truncate the file and report success.
                val out = ByteArrayOutputStream()
                if (!merged.compress(outputFormat, quality, out)) {
                    throw IOException("Bitmap.compress returned false for $outputFormat")
                }
                val bytes = out.toByteArray()
                if (bytes.isEmpty()) throw IOException("Bitmap.compress produced no bytes for $outputFormat")
                ImageMetadataWriter.embed(bytes, metadata, baseBitmap.width, baseBitmap.height)
            } finally {
                merged.recycle()
            }
        }
    }
}
