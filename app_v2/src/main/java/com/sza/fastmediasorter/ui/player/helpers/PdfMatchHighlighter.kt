package com.sza.fastmediasorter.ui.player.helpers

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.widget.ImageView
import androidx.core.content.ContextCompat
import androidx.core.view.doOnPreDraw
import androidx.recyclerview.widget.RecyclerView
import com.github.chrisbanes.photoview.PhotoView
import com.sza.fastmediasorter.R
import java.lang.ref.WeakReference

/**
 * Paints the match boxes of one page over the image views that show it, and brings the current match into
 * sight. The boxes live in the view overlay, so the page bitmap stays clean for recognition, translation
 * and sharing.
 */
internal class PdfMatchHighlighter {
    private val attached = mutableMapOf<ImageView, Drawable>()

    fun attach(view: ImageView, hit: PdfFindHit) {
        detach(view)
        val page = view.shownBitmap() ?: return
        val drawable = PdfMatchDrawable(view, page, hit.matches.marks, hit.matchIndex)
        view.overlay.add(drawable)
        attached[view] = drawable
        // The overlay invalidates only the drawable bounds, which this drawable does not use.
        view.invalidate()
    }

    fun detach(view: ImageView) {
        attached.remove(view)?.let { view.overlay.remove(it) }
        view.invalidate()
    }

    fun clear() {
        attached.keys.toList().forEach { detach(it) }
    }

    /** Pans a zoomed page so the current match is inside the middle of the view. */
    fun reveal(photoView: PhotoView, hit: PdfFindHit) {
        val mark = hit.currentMarks.firstOrNull() ?: return
        photoView.doOnPreDraw {
            val target = RectF()
            val middle = RectF(0f, 0f, photoView.width.toFloat(), photoView.height.toFloat())
            middle.inset(photoView.width * REVEAL_INSET, photoView.height * REVEAL_INSET)
            val outOfSight = photoView.mapMark(mark, target) && !middle.contains(target.centerX(), target.centerY())
            if (outOfSight) {
                val matrix = Matrix()
                photoView.getSuppMatrix(matrix)
                matrix.postTranslate(middle.centerX() - target.centerX(), middle.centerY() - target.centerY())
                // PhotoView clamps the translation to the page, so an unzoomed page does not move.
                photoView.setSuppMatrix(matrix)
            }
        }
        photoView.invalidate()
    }

    /** Scrolls the page [list] so the current match on [page] is visible. */
    fun reveal(list: RecyclerView, page: ImageView, hit: PdfFindHit) {
        val mark = hit.currentMarks.firstOrNull() ?: return
        page.doOnPreDraw {
            val target = RectF()
            if (page.isAttachedToWindow && page.mapMark(mark, target)) {
                val origin = Rect()
                list.offsetDescendantRectToMyCoords(page, origin)
                val top = origin.top + target.top
                val inSight = top >= list.height * REVEAL_INSET && top <= list.height * (1 - REVEAL_INSET)
                if (!inSight) list.post { list.scrollBy(0, (top - list.height * LIST_TARGET).toInt()) }
            }
        }
        page.invalidate()
    }

    private companion object {
        const val REVEAL_INSET = 0.15f
        const val LIST_TARGET = 0.33f
    }
}

private fun ImageView.shownBitmap(): Bitmap? = (drawable as? BitmapDrawable)?.bitmap

/** Writes the view coordinates of [mark] into [out]; false when the view shows no image. */
private fun ImageView.mapMark(mark: PdfMarkBox, out: RectF): Boolean {
    val image = drawable ?: return false
    val width = image.intrinsicWidth
    val height = image.intrinsicHeight
    out.set(mark.left * width, mark.top * height, mark.right * width, mark.bottom * height)
    imageMatrix.mapRect(out)
    out.offset(paddingLeft.toFloat(), paddingTop.toFloat())
    return true
}

private class PdfMatchDrawable(
    private val view: ImageView,
    page: Bitmap,
    private val marks: List<List<PdfMarkBox>>,
    private val current: Int,
) : Drawable() {
    private val page = WeakReference(page)
    private val rect = RectF()
    private val matchPaint = Paint().apply { color = ContextCompat.getColor(view.context, R.color.pdf_search_match) }
    private val currentPaint = Paint().apply {
        color = ContextCompat.getColor(view.context, R.color.pdf_search_match_current)
    }
    private val outlinePaint = Paint().apply {
        color = ContextCompat.getColor(view.context, R.color.pdf_search_match_current_outline)
        style = Paint.Style.STROKE
        strokeWidth = view.resources.displayMetrics.density * OUTLINE_DP
    }

    override fun draw(canvas: Canvas) {
        // The boxes belong to one render; a view that moved on to another image must not carry them.
        val shown = view.shownBitmap()
        if (shown == null || shown !== page.get()) return
        marks.forEachIndexed { index, boxes ->
            boxes.forEach { drawMark(canvas, it, index == current) }
        }
    }

    private fun drawMark(canvas: Canvas, mark: PdfMarkBox, isCurrent: Boolean) {
        if (!view.mapMark(mark, rect)) return
        canvas.drawRect(rect, if (isCurrent) currentPaint else matchPaint)
        if (isCurrent) canvas.drawRect(rect, outlinePaint)
    }

    override fun setAlpha(alpha: Int) = Unit

    override fun setColorFilter(colorFilter: ColorFilter?) = Unit

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    private companion object {
        const val OUTLINE_DP = 2f
    }
}
