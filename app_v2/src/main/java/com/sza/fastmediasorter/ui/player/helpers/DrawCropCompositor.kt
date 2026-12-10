package com.sza.fastmediasorter.ui.player.helpers

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.RectF
import com.sza.fastmediasorter.domain.usecase.MergeDrawOverlayUseCase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Turns a crop selection into a new cropped working composite for the draw editor (S0679).
 *
 * The base layer comes from [DrawSaveCompositor]: the source at full resolution, or the previous crop
 * result, or the on-screen bitmap when the source cannot be read. Existing annotations are cropped to the
 * same region and baked into the result so the user keeps drawing on the cropped image.
 *
 * No UI. All bitmap work runs off the main thread; intermediates this class owns are recycled.
 */
class DrawCropCompositor(
    private val saveCompositor: DrawSaveCompositor,
    private val mergeDrawOverlayUseCase: MergeDrawOverlayUseCase
) {

    /**
     * @param source         The picture being edited (its displayed bitmap is not recycled).
     * @param overlayBitmap  Draw-canvas overlay (annotations); null/absent -> base crop only.
     * @param displayRect    Where the image is drawn, in canvas coordinates.
     * @param selectionRect  User crop selection, in canvas coordinates.
     * @return new cropped working bitmap with annotations baked in.
     */
    suspend fun composeCroppedWorkingImage(
        source: DrawSaveCompositor.Source,
        overlayBitmap: Bitmap?,
        displayRect: RectF,
        selectionRect: RectF
    ): Bitmap = withContext(Dispatchers.Default) {
        val intersection = RectF(selectionRect)
        if (!intersection.intersect(displayRect) ||
            intersection.width() < 1f || intersection.height() < 1f
        ) {
            throw IllegalArgumentException("Crop selection does not overlap the image")
        }
        val normalised = RectF(
            ((intersection.left - displayRect.left) / displayRect.width()).coerceIn(0f, 1f),
            ((intersection.top - displayRect.top) / displayRect.height()).coerceIn(0f, 1f),
            ((intersection.right - displayRect.left) / displayRect.width()).coerceIn(0f, 1f),
            ((intersection.bottom - displayRect.top) / displayRect.height()).coerceIn(0f, 1f)
        )

        val base = saveCompositor.baseFor(source)
        val croppedBase = cropBitmap(base.bitmap, normalised)
        val result = if (overlayBitmap == null) croppedBase else bakeOverlay(croppedBase, overlayBitmap, intersection)
        // createBitmap returns its input for a whole-image selection, so nothing still in use is recycled.
        if (croppedBase !== base.bitmap && croppedBase !== result) croppedBase.recycle()
        if (base.bitmap !== result) base.release()
        saveCompositor.markCropped(result, base.isFullResolution)
        result
    }

    private suspend fun bakeOverlay(croppedBase: Bitmap, overlay: Bitmap, intersection: RectF): Bitmap {
        // Lossless intermediate: the working composite is re-compressed once on final save/share.
        val mergedBytes = mergeDrawOverlayUseCase
            .execute(croppedBase, overlay, Bitmap.CompressFormat.PNG, imageOnOverlay = intersection)
            .getOrThrow()
        return BitmapFactory.decodeByteArray(mergedBytes, 0, mergedBytes.size)
            ?: throw IllegalStateException("Failed to decode merged crop bitmap")
    }

    private fun cropBitmap(base: Bitmap, normalised: RectF): Bitmap {
        val bx = (normalised.left * base.width).toInt().coerceIn(0, base.width)
        val by = (normalised.top * base.height).toInt().coerceIn(0, base.height)
        val bw = (normalised.width() * base.width).toInt().coerceAtLeast(1).coerceAtMost(base.width - bx)
        val bh = (normalised.height() * base.height).toInt().coerceAtLeast(1).coerceAtMost(base.height - by)
        return Bitmap.createBitmap(base, bx, by, bw, bh)
    }
}
