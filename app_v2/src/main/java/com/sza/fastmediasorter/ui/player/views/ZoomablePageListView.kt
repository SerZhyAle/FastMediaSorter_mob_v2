package com.sza.fastmediasorter.ui.player.views

import android.content.Context
import android.graphics.Canvas
import android.graphics.Matrix
import android.os.SystemClock
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.ViewConfiguration
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Vertical page list that zooms as one surface: the canvas is scaled about the top edge and
 * panned horizontally, while layout stays at 1x.
 *
 * Touch events reach [RecyclerView] through the inverse transform, so vertical scroll and fling
 * track the finger at any zoom and children see their own layout coordinates (find marks, links).
 * The bottom padding grows with the zoom because only `height / zoom` of layout space is on screen;
 * without it the end of the last page could not be scrolled into view.
 */
class ZoomablePageListView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : RecyclerView(context, attrs, defStyleAttr) {

    /** Told when a pinch ends or a button step lands, with the zoom it settled on. */
    fun interface OnZoomSettledListener {
        fun onZoomSettled(zoom: Float)
    }

    var zoom: Float = MIN_ZOOM
        private set

    private var panX = 0f
    private val basePaddingBottom = paddingBottom
    private val inverse = Matrix()
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var zoomSettledListener: OnZoomSettledListener? = null

    // Set once a pinch starts: the list already got ACTION_CANCEL and must not see the rest of
    // that gesture, or the second finger would turn into a vertical jump.
    private var listTouchCancelled = false
    private var isPanning = false
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                cancelListTouch()
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                applyZoom(zoom * detector.scaleFactor, detector.focusX, detector.focusY)
                return true
            }

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                zoomSettledListener?.onZoomSettled(zoom)
            }
        },
    )

    fun setOnZoomSettledListener(listener: OnZoomSettledListener?) {
        zoomSettledListener = listener
    }

    /** One multiplicative zoom step about the view centre, clamped to the list's range. */
    fun stepZoom(factor: Float) {
        applyZoom(zoom * factor, width / 2f, height / 2f)
        zoomSettledListener?.onZoomSettled(zoom)
    }

    /** Back to fit-to-width with no pan; does not notify, the caller re-renders on its own. */
    fun resetZoom() {
        zoom = MIN_ZOOM
        panX = 0f
        updateBottomPadding()
        invalidate()
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(ev)
        val action = ev.actionMasked
        if (action == MotionEvent.ACTION_DOWN) {
            listTouchCancelled = false
            isPanning = false
            downX = ev.x
            downY = ev.y
            lastX = ev.x
        }
        val handled = if (listTouchCancelled) {
            true
        } else {
            trackPan(ev)
            dispatchMapped(ev)
        }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            listTouchCancelled = false
            isPanning = false
        }
        return handled
    }

    override fun dispatchDraw(canvas: Canvas) {
        val saved = canvas.save()
        canvas.translate(-panX, 0f)
        canvas.scale(zoom, zoom)
        super.dispatchDraw(canvas)
        canvas.restoreToCount(saved)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        panX = clampPan(panX)
        updateBottomPadding()
    }

    private fun dispatchMapped(ev: MotionEvent): Boolean {
        inverse.setTranslate(panX, 0f)
        inverse.postScale(1f / zoom, 1f / zoom)
        val mapped = MotionEvent.obtain(ev)
        mapped.transform(inverse)
        val handled = super.dispatchTouchEvent(mapped)
        mapped.recycle()
        return handled
    }

    private fun trackPan(ev: MotionEvent) {
        if (ev.actionMasked != MotionEvent.ACTION_MOVE || ev.pointerCount != 1 || zoom <= MIN_ZOOM) return
        val dx = ev.x - downX
        if (!isPanning && abs(dx) > touchSlop && abs(dx) > abs(ev.y - downY)) {
            isPanning = true
        }
        if (isPanning) {
            panX = clampPan(panX - (ev.x - lastX))
            invalidate()
        }
        lastX = ev.x
    }

    private fun cancelListTouch() {
        if (listTouchCancelled) return
        val now = SystemClock.uptimeMillis()
        val cancel = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
        super.dispatchTouchEvent(cancel)
        cancel.recycle()
        listTouchCancelled = true
    }

    private fun applyZoom(target: Float, focusX: Float, focusY: Float) {
        val newZoom = target.coerceIn(MIN_ZOOM, MAX_ZOOM)
        if (newZoom == zoom) return
        val contentX = (focusX + panX) / zoom
        val contentY = focusY / zoom
        zoom = newZoom
        panX = clampPan(contentX * newZoom - focusX)
        updateBottomPadding()
        val dy = (contentY - focusY / newZoom).roundToInt()
        if (dy != 0) scrollBy(0, dy)
        invalidate()
    }

    private fun clampPan(value: Float): Float = value.coerceIn(0f, (width * (zoom - 1f)).coerceAtLeast(0f))

    private fun updateBottomPadding() {
        val extra = (height - height / zoom).roundToInt()
        val bottom = basePaddingBottom + extra
        if (bottom != paddingBottom) setPadding(paddingLeft, paddingTop, paddingRight, bottom)
    }

    companion object {
        const val MIN_ZOOM = 1f
        const val MAX_ZOOM = 4f
    }
}
