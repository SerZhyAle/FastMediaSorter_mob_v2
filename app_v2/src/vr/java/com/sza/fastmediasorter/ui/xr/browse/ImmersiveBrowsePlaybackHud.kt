package com.sza.fastmediasorter.ui.xr.browse

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.RectF
import android.graphics.Typeface

/**
 * Compact lower-third playback control strip for [ImmersiveBrowseActivity].
 * Keeps GRID, optional PLAY/PAUSE (video), HIDE, and EXIT reachable by controller ray or hand pinch
 * so users are never trapped in media playback without Android Back.
 */
class ImmersiveBrowsePlaybackHud {

    enum class Action { NONE, BACK_TO_GRID, PLAY_PAUSE, HIDE, EXIT }

    var gridLabel: String = DEFAULT_GRID_LABEL
    var playLabel: String = DEFAULT_PLAY_LABEL
    var pauseLabel: String = DEFAULT_PAUSE_LABEL
    var hideLabel: String = DEFAULT_HIDE_LABEL
    var exitLabel: String = DEFAULT_EXIT_LABEL

    var onAction: ((Action) -> Unit)? = null

    var hoveredAction: Action = Action.NONE
        private set

    private var isTriggerPressed = false

    val gridBounds = RectF()
    val playPauseBounds = RectF()
    val hideBounds = RectF()
    val exitBounds = RectF()

    private val stripRect = RectF(0f, 0f, STRIP_WIDTH.toFloat(), STRIP_HEIGHT.toFloat())
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(BG_ALPHA, BG_RED, BG_GREEN, BG_BLUE)
        style = Paint.Style.FILL
    }
    private val buttonPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(ALPHA_OPAQUE, BTN_RED, BTN_GREEN, BTN_BLUE)
        style = Paint.Style.FILL
    }
    private val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(ALPHA_OPAQUE, ACCENT_RED, ACCENT_GREEN, ACCENT_BLUE)
        style = Paint.Style.FILL
    }
    private val exitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(ALPHA_OPAQUE, EXIT_RED, EXIT_GREEN, EXIT_BLUE)
        style = Paint.Style.FILL
    }
    private val highlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(ALPHA_OPAQUE, HIGHLIGHT_RED, HIGHLIGHT_GREEN, HIGHLIGHT_BLUE)
        style = Paint.Style.STROKE
        strokeWidth = HIGHLIGHT_STROKE
    }
    private val buttonTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = BUTTON_TEXT_SIZE
        typeface = Typeface.DEFAULT_BOLD
    }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = TITLE_TEXT_SIZE
        typeface = Typeface.DEFAULT_BOLD
    }

    fun resetInteraction() {
        hoveredAction = Action.NONE
        isTriggerPressed = false
    }

    fun layout(isVideo: Boolean) {
        val top = (STRIP_HEIGHT - BUTTON_HEIGHT) / 2f
        val bottom = top + BUTTON_HEIGHT
        gridBounds.set(MARGIN, top, MARGIN + GRID_BTN_W, bottom)

        val exitRight = STRIP_WIDTH - MARGIN
        exitBounds.set(exitRight - EXIT_BTN_W, top, exitRight, bottom)
        hideBounds.set(exitBounds.left - GAP - HIDE_BTN_W, top, exitBounds.left - GAP, bottom)

        if (isVideo) {
            val playLeft = hideBounds.left - GAP - PLAY_BTN_W
            playPauseBounds.set(playLeft, top, playLeft + PLAY_BTN_W, bottom)
        } else {
            playPauseBounds.setEmpty()
        }
    }

    fun draw(canvas: Canvas, title: String, isVideo: Boolean, isPlaying: Boolean) {
        layout(isVideo)
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        canvas.drawRoundRect(stripRect, STRIP_CORNER, STRIP_CORNER, bgPaint)

        drawButton(canvas, gridBounds, gridLabel, accentPaint, hoveredAction == Action.BACK_TO_GRID)
        if (isVideo && !playPauseBounds.isEmpty) {
            val label = if (isPlaying) pauseLabel else playLabel
            drawButton(canvas, playPauseBounds, label, buttonPaint, hoveredAction == Action.PLAY_PAUSE)
        }
        drawButton(canvas, hideBounds, hideLabel, buttonPaint, hoveredAction == Action.HIDE)
        drawButton(canvas, exitBounds, exitLabel, exitPaint, hoveredAction == Action.EXIT)

        val titleStart = gridBounds.right + GAP
        val titleEnd = if (playPauseBounds.isEmpty) hideBounds.left - GAP else playPauseBounds.left - GAP
        if (title.isNotEmpty() && titleEnd > titleStart) {
            val fitted = ellipsize(title, titlePaint, titleEnd - titleStart)
            val titleY = STRIP_HEIGHT / 2f - (titlePaint.descent() + titlePaint.ascent()) / 2f
            canvas.drawText(fitted, titleStart, titleY, titlePaint)
        }
    }

    /**
     * Updates hover and dispatches rising-edge clicks. Returns true when [hoveredAction] changed
     * so the host can repaint the strip only on visual transitions.
     */
    fun dispatch(uvX: Float, uvY: Float, isHover: Boolean, isClick: Boolean): Boolean {
        val previousHover = hoveredAction
        if (!isHover) {
            hoveredAction = Action.NONE
            isTriggerPressed = false
            return hoveredAction != previousHover
        }

        val px = uvX * STRIP_WIDTH
        val py = (1f - uvY) * STRIP_HEIGHT
        val clickTriggered = isClick && !isTriggerPressed
        isTriggerPressed = isClick

        val resolved = resolveHit(px, py)
        hoveredAction = resolved
        if (clickTriggered && resolved != Action.NONE) {
            onAction?.invoke(resolved)
        }
        return hoveredAction != previousHover
    }

    private fun resolveHit(px: Float, py: Float): Action = when {
        gridBounds.contains(px, py) -> Action.BACK_TO_GRID
        !playPauseBounds.isEmpty && playPauseBounds.contains(px, py) -> Action.PLAY_PAUSE
        hideBounds.contains(px, py) -> Action.HIDE
        exitBounds.contains(px, py) -> Action.EXIT
        else -> Action.NONE
    }

    private fun drawButton(
        canvas: Canvas,
        bounds: RectF,
        label: String,
        paint: Paint,
        hovered: Boolean,
    ) {
        canvas.drawRoundRect(bounds, BUTTON_CORNER, BUTTON_CORNER, paint)
        val textW = buttonTextPaint.measureText(label)
        val textX = bounds.centerX() - textW / 2f
        val textY = bounds.centerY() - (buttonTextPaint.descent() + buttonTextPaint.ascent()) / 2f
        canvas.drawText(label, textX, textY, buttonTextPaint)
        if (hovered) {
            canvas.drawRoundRect(bounds, BUTTON_CORNER, BUTTON_CORNER, highlightPaint)
        }
    }

    private fun ellipsize(text: String, paint: Paint, maxWidth: Float): String {
        if (paint.measureText(text) <= maxWidth) return text
        val ellipsisWidth = paint.measureText(ELLIPSIS)
        var end = text.length
        while (end > 0 && paint.measureText(text, 0, end) + ellipsisWidth > maxWidth) {
            end--
        }
        return text.substring(0, end) + ELLIPSIS
    }

    companion object {
        const val STRIP_WIDTH = 1536
        const val STRIP_HEIGHT = 216

        private const val MARGIN = 28f
        private const val GAP = 20f
        private const val BUTTON_HEIGHT = 124f
        private const val GRID_BTN_W = 220f
        private const val PLAY_BTN_W = 220f
        private const val HIDE_BTN_W = 190f
        private const val EXIT_BTN_W = 190f
        private const val STRIP_CORNER = 36f
        private const val BUTTON_CORNER = 20f
        private const val HIGHLIGHT_STROKE = 6f
        private const val BUTTON_TEXT_SIZE = 38f
        private const val TITLE_TEXT_SIZE = 40f

        private const val ALPHA_OPAQUE = 255
        private const val BG_ALPHA = 225
        private const val BG_RED = 15
        private const val BG_GREEN = 15
        private const val BG_BLUE = 25
        private const val BTN_RED = 48
        private const val BTN_GREEN = 54
        private const val BTN_BLUE = 74
        private const val ACCENT_RED = 66
        private const val ACCENT_GREEN = 165
        private const val ACCENT_BLUE = 245
        private const val EXIT_RED = 198
        private const val EXIT_GREEN = 62
        private const val EXIT_BLUE = 62
        private const val HIGHLIGHT_RED = 255
        private const val HIGHLIGHT_GREEN = 193
        private const val HIGHLIGHT_BLUE = 7

        private const val DEFAULT_GRID_LABEL = "GRID"
        private const val DEFAULT_PLAY_LABEL = "PLAY"
        private const val DEFAULT_PAUSE_LABEL = "PAUSE"
        private const val DEFAULT_HIDE_LABEL = "HIDE"
        private const val DEFAULT_EXIT_LABEL = "EXIT"
        private const val ELLIPSIS = "…"
    }
}
