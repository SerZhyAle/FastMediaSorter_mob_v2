package com.sza.fastmediasorter.ui.trim.views

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.widget.SeekBar
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import com.google.android.material.color.MaterialColors
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.model.ClipTrimDefaults
import kotlin.math.abs

/**
 * Interactive clip trim timeline showing either video thumbnails or an audio amplitude waveform,
 * draggable Start and End handles with 48dp hit zones, a live playhead cursor, and D-pad support.
 */
class ClipTimelineView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    interface Listener {
        fun onRangeChanged(startMs: Long, endMs: Long, isScrubbing: Boolean)
    }

    private enum class ActiveHandle {
        NONE,
        START,
        END,
    }

    private var listener: Listener? = null
    private var totalDurationMs: Long = 0L
    private var minSelectionMs: Long = ClipTrimDefaults.MIN_CLIP_DURATION_MS
    private var startMs: Long = 0L
    private var endMs: Long = 0L
    private var playheadMs: Long = 0L
    private var thumbnails: List<Bitmap> = emptyList()
    private var amplitudes: FloatArray = FloatArray(0)
    private var dragHandle: ActiveHandle = ActiveHandle.NONE
    private var keyboardHandle: ActiveHandle = ActiveHandle.START

    private val handleWidthPx = resources.getDimension(R.dimen.clip_trim_handle_width)
    private val touchHalfWidthPx = resources.getDimension(R.dimen.clip_trim_handle_touch_width) / 2f
    private val cornerRadiusPx = resources.getDimension(R.dimen.clip_trim_timeline_corner_radius)
    private val strokeWidthPx = resources.getDimension(R.dimen.clip_trim_timeline_stroke_width)
    private val playheadWidthPx = resources.getDimension(R.dimen.clip_trim_playhead_width)

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val waveformPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val dimPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokeWidthPx
    }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val activeHandlePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val handleGripPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = strokeWidthPx
        strokeCap = Paint.Cap.ROUND
    }
    private val playheadPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = playheadWidthPx
    }

    private val trackRect = RectF()
    private val srcRect = Rect()
    private val dstRect = RectF()
    private val leftDimRect = RectF()
    private val rightDimRect = RectF()
    private val selectionRect = RectF()
    private val handleRect = RectF()

    init {
        isFocusable = true
        isClickable = true
        val primary = MaterialColors.getColor(this, androidx.appcompat.R.attr.colorPrimary, Color.BLUE)
        val tertiary = MaterialColors.getColor(this, com.google.android.material.R.attr.colorTertiary, primary)
        val onPrimary = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnPrimary, Color.WHITE)
        val surfaceVariant = MaterialColors.getColor(
            this,
            com.google.android.material.R.attr.colorSurfaceVariant,
            Color.DKGRAY,
        )
        trackPaint.color = surfaceVariant
        waveformPaint.color = primary
        dimPaint.color = Color.argb(DIM_ALPHA, 0, 0, 0)
        borderPaint.color = primary
        handlePaint.color = primary
        activeHandlePaint.color = tertiary
        handleGripPaint.color = onPrimary
        playheadPaint.color = onPrimary
        ViewCompat.setAccessibilityDelegate(
            this,
            object : AccessibilityDelegateCompat() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = SeekBar::class.java.name
                    val summary = "${ClipTrimDefaults.formatTrimDuration(startMs)} - " +
                        ClipTrimDefaults.formatTrimDuration(endMs)
                    info.stateDescription = summary
                    // D-pad left/right move only the handle that up/down selected, so TalkBack
                    // and keyboard users must hear which one it is.
                    info.hintText = context.getString(
                        if (keyboardHandle == ActiveHandle.END) {
                            R.string.clip_trim_cd_end_handle
                        } else {
                            R.string.clip_trim_cd_start_handle
                        },
                    )
                }
            },
        )
    }

    fun setListener(listener: Listener?) {
        this.listener = listener
    }

    fun configure(
        durationMs: Long,
        startMs: Long,
        endMs: Long,
        minClipDurationMs: Long = ClipTrimDefaults.MIN_CLIP_DURATION_MS,
    ) {
        this.totalDurationMs = durationMs.coerceAtLeast(1L)
        this.minSelectionMs = minClipDurationMs.coerceIn(1L, this.totalDurationMs)
        this.startMs = startMs.coerceIn(0L, this.totalDurationMs - this.minSelectionMs)
        this.endMs = endMs.coerceIn(this.startMs + this.minSelectionMs, this.totalDurationMs)
        this.playheadMs = this.startMs
        invalidate()
    }

    fun setVideoThumbnails(bitmaps: List<Bitmap>) {
        thumbnails = bitmaps
        amplitudes = FloatArray(0)
        invalidate()
    }

    fun setAudioAmplitudes(values: FloatArray) {
        amplitudes = values
        thumbnails = emptyList()
        invalidate()
    }

    fun setPlayheadMs(positionMs: Long) {
        playheadMs = positionMs.coerceIn(startMs, endMs)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val usableLeft = handleWidthPx
        val usableRight = (width - handleWidthPx).coerceAtLeast(usableLeft + 1f)
        val trackTop = paddingTop.toFloat()
        val trackBottom = (height - paddingBottom).toFloat().coerceAtLeast(trackTop + 1f)
        trackRect.set(usableLeft, trackTop, usableRight, trackBottom)

        canvas.drawRoundRect(trackRect, cornerRadiusPx, cornerRadiusPx, trackPaint)
        drawMediaStrip(canvas, usableLeft, trackTop, usableRight, trackBottom)

        val startX = msToX(startMs, usableLeft, usableRight)
        val endX = msToX(endMs, usableLeft, usableRight)

        leftDimRect.set(usableLeft, trackTop, startX, trackBottom)
        rightDimRect.set(endX, trackTop, usableRight, trackBottom)
        canvas.drawRect(leftDimRect, dimPaint)
        canvas.drawRect(rightDimRect, dimPaint)

        selectionRect.set(startX, trackTop + strokeWidthPx / 2f, endX, trackBottom - strokeWidthPx / 2f)
        canvas.drawRect(selectionRect, borderPaint)

        val playheadX = msToX(playheadMs, usableLeft, usableRight)
        canvas.drawLine(playheadX, trackTop, playheadX, trackBottom, playheadPaint)

        drawHandle(canvas, startX - handleWidthPx, startX, trackTop, trackBottom, ActiveHandle.START)
        drawHandle(canvas, endX, endX + handleWidthPx, trackTop, trackBottom, ActiveHandle.END)
    }

    private fun drawMediaStrip(
        canvas: Canvas,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
    ) {
        val stripWidth = (right - left).coerceAtLeast(1f)
        val stripHeight = (bottom - top).coerceAtLeast(1f)
        if (thumbnails.isNotEmpty()) {
            val tileWidth = stripWidth / thumbnails.size
            thumbnails.forEachIndexed { index, bitmap ->
                if (!bitmap.isRecycled) {
                    srcRect.set(0, 0, bitmap.width, bitmap.height)
                    val tileLeft = left + index * tileWidth
                    dstRect.set(tileLeft, top, tileLeft + tileWidth, bottom)
                    canvas.drawBitmap(bitmap, srcRect, dstRect, null)
                }
            }
        } else if (amplitudes.isNotEmpty()) {
            val barSlot = stripWidth / amplitudes.size
            val barWidth = (barSlot * BAR_FILL_RATIO).coerceAtLeast(MIN_BAR_PX)
            val centerY = top + stripHeight / 2f
            amplitudes.forEachIndexed { index, level ->
                val barHalfHeight = (stripHeight * WAVEFORM_MAX_HEIGHT_RATIO * level) / 2f
                val barLeft = left + index * barSlot + (barSlot - barWidth) / 2f
                dstRect.set(barLeft, centerY - barHalfHeight, barLeft + barWidth, centerY + barHalfHeight)
                canvas.drawRoundRect(dstRect, barWidth / 2f, barWidth / 2f, waveformPaint)
            }
        }
    }

    private fun drawHandle(
        canvas: Canvas,
        left: Float,
        right: Float,
        top: Float,
        bottom: Float,
        handle: ActiveHandle,
    ) {
        val paint = if (dragHandle == handle || (hasFocus() && keyboardHandle == handle)) {
            activeHandlePaint
        } else {
            handlePaint
        }
        handleRect.set(left, top, right, bottom)
        canvas.drawRoundRect(handleRect, cornerRadiusPx / 2f, cornerRadiusPx / 2f, paint)
        val cx = (left + right) / 2f
        val gripTop = top + (bottom - top) * GRIP_TOP_RATIO
        val gripBottom = top + (bottom - top) * GRIP_BOTTOM_RATIO
        canvas.drawLine(cx, gripTop, cx, gripBottom, handleGripPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (totalDurationMs <= 0L) return super.onTouchEvent(event)
        val usableLeft = handleWidthPx
        val usableRight = (width - handleWidthPx).coerceAtLeast(usableLeft + 1f)
        val handled = when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val startX = msToX(startMs, usableLeft, usableRight)
                val endX = msToX(endMs, usableLeft, usableRight)
                val distStart = abs(event.x - startX)
                val distEnd = abs(event.x - endX)
                dragHandle = when {
                    distStart <= touchHalfWidthPx && distStart <= distEnd -> ActiveHandle.START
                    distEnd <= touchHalfWidthPx -> ActiveHandle.END
                    else -> ActiveHandle.NONE
                }
                if (dragHandle != ActiveHandle.NONE) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    keyboardHandle = dragHandle
                    invalidate()
                }
                dragHandle != ActiveHandle.NONE
            }
            MotionEvent.ACTION_MOVE -> {
                if (dragHandle != ActiveHandle.NONE) {
                    applyHandleX(dragHandle, event.x, usableLeft, usableRight, isScrubbing = true)
                    true
                } else {
                    false
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val wasDragging = dragHandle != ActiveHandle.NONE
                if (wasDragging) {
                    applyHandleX(dragHandle, event.x, usableLeft, usableRight, isScrubbing = false)
                    dragHandle = ActiveHandle.NONE
                    parent?.requestDisallowInterceptTouchEvent(false)
                    performClick()
                    invalidate()
                }
                wasDragging
            }
            else -> false
        }
        return handled || super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (totalDurationMs <= 0L) return super.onKeyDown(keyCode, event)
        val stepMs = (totalDurationMs / KEYBOARD_STEPS).coerceAtLeast(MIN_STEP_MS)
        val consumed = when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                keyboardHandle = if (keyboardHandle == ActiveHandle.START) ActiveHandle.END else ActiveHandle.START
                invalidate()
                sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED)
                true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                nudgeActiveHandle(-stepMs)
                true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                nudgeActiveHandle(stepMs)
                true
            }
            else -> false
        }
        return consumed || super.onKeyDown(keyCode, event)
    }

    private fun nudgeActiveHandle(deltaMs: Long) {
        if (keyboardHandle == ActiveHandle.START) {
            val nextStart = (startMs + deltaMs).coerceIn(0L, endMs - minSelectionMs)
            updateBounds(nextStart, endMs, isScrubbing = false)
        } else {
            val nextEnd = (endMs + deltaMs).coerceIn(startMs + minSelectionMs, totalDurationMs)
            updateBounds(startMs, nextEnd, isScrubbing = false)
        }
    }

    private fun applyHandleX(
        handle: ActiveHandle,
        x: Float,
        usableLeft: Float,
        usableRight: Float,
        isScrubbing: Boolean,
    ) {
        val ratio = ((x - usableLeft) / (usableRight - usableLeft)).coerceIn(0f, 1f)
        val targetMs = (ratio * totalDurationMs).toLong()
        if (handle == ActiveHandle.START) {
            updateBounds(targetMs.coerceIn(0L, endMs - minSelectionMs), endMs, isScrubbing)
        } else if (handle == ActiveHandle.END) {
            updateBounds(startMs, targetMs.coerceIn(startMs + minSelectionMs, totalDurationMs), isScrubbing)
        }
    }

    private fun updateBounds(nextStart: Long, nextEnd: Long, isScrubbing: Boolean) {
        startMs = nextStart
        endMs = nextEnd
        playheadMs = playheadMs.coerceIn(startMs, endMs)
        invalidate()
        sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED)
        listener?.onRangeChanged(startMs, endMs, isScrubbing)
    }

    private fun msToX(ms: Long, usableLeft: Float, usableRight: Float): Float {
        val span = (usableRight - usableLeft).coerceAtLeast(1f)
        val ratio = (ms.toFloat() / totalDurationMs.coerceAtLeast(1L).toFloat()).coerceIn(0f, 1f)
        return usableLeft + span * ratio
    }

    private companion object {
        const val DIM_ALPHA = 140
        const val BAR_FILL_RATIO = 0.65f
        const val WAVEFORM_MAX_HEIGHT_RATIO = 0.8f
        const val MIN_BAR_PX = 2f
        const val GRIP_TOP_RATIO = 0.3f
        const val GRIP_BOTTOM_RATIO = 0.7f
        const val KEYBOARD_STEPS = 40L
        const val MIN_STEP_MS = 250L
    }
}
