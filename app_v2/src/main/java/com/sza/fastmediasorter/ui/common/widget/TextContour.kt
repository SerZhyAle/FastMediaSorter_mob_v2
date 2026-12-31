package com.sza.fastmediasorter.ui.common.widget

import android.content.Context
import android.graphics.Paint
import android.util.AttributeSet
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.content.res.use
import androidx.core.graphics.ColorUtils
import com.sza.fastmediasorter.R

/**
 * The contour settings and draw pass shared by [OutlinedTextView] and [OutlinedTextClock]: one
 * styleable, one pair of default resources, one width rule and one two-pass draw - so a launcher
 * gadget and a camera overlay cannot drift into two different-looking contours.
 *
 * Read once per view: [strokeWidth] runs inside onDraw, and a launcher desktop holds dozens of these.
 * [draw] owns the stroke-then-fill pass and [isDrawing] reports the colour swap it makes mid-draw, so
 * a view's `invalidate()` override can swallow the redraw that swap would otherwise trigger.
 */
internal class TextContour(
    private val explicitColor: Int?,
    private val darkStrokeColor: Int,
    private val lightStrokeColor: Int,
    private val widthPx: Float,
    private val scale: Float,
) {

    val color: Int
        get() = explicitColor ?: darkStrokeColor

    var isDrawing = false
        private set

    val isEnabled: Boolean
        get() = widthPx > 0f || scale > 0f

    /**
     * A fixed width unless the view asked for a proportional one. Autosizing text changes its size
     * between frames, so the proportional form is resolved per draw rather than in init, and the
     * fixed width acts as its floor - at the small end a percentage alone rounds down to nothing.
     */
    fun strokeWidth(textSize: Float): Float =
        if (scale > 0f) (textSize * scale).coerceAtLeast(widthPx) else widthPx

    // Dark ink in light themes needs a light halo rather than a dark outline that smudges glyphs.
    internal fun resolveStrokeColor(fillColor: Int): Int =
        resolveStrokeColorFor(fillColor, explicitColor, darkStrokeColor, lightStrokeColor)

    /**
     * Draws [view] twice through [superDraw] - a contour stroke pass, then the normal fill on top -
     * or once when the contour is off. The fill colours are restored before the second pass, so the
     * view keeps whatever colour state it had before the draw.
     */
    fun draw(view: TextView, superDraw: () -> Unit) {
        val stroke = strokeWidth(view.paint.textSize)
        if (!isEnabled || stroke <= 0f) {
            superDraw()
            return
        }
        isDrawing = true
        val fillColors = view.textColors
        val strokeColor = resolveStrokeColor(view.currentTextColor)
        val prevJoin = view.paint.strokeJoin
        view.paint.style = Paint.Style.STROKE
        view.paint.strokeWidth = stroke
        view.paint.strokeJoin = Paint.Join.ROUND
        view.setTextColor(strokeColor)
        superDraw()
        view.paint.strokeJoin = prevJoin
        view.paint.style = Paint.Style.FILL
        view.setTextColor(fillColors)
        superDraw()
        isDrawing = false
    }

    companion object {
        const val DARK_TEXT_LUMINANCE_THRESHOLD = 0.35

        fun resolveStrokeColorFor(
            fillColor: Int,
            explicitColor: Int?,
            darkStrokeColor: Int,
            lightStrokeColor: Int,
        ): Int = when {
            explicitColor != null -> explicitColor
            ColorUtils.calculateLuminance(fillColor) < DARK_TEXT_LUMINANCE_THRESHOLD -> lightStrokeColor
            else -> darkStrokeColor
        }

        fun read(context: Context, attrs: AttributeSet?, defStyleAttr: Int): TextContour {
            val darkStrokeColor = ContextCompat.getColor(context, R.color.outline_text_stroke)
            val lightStrokeColor = ContextCompat.getColor(context, R.color.outline_text_stroke_on_light)
            var explicitColor: Int? = null
            var widthPx = context.resources.getDimension(R.dimen.outline_text_stroke_width)
            var scale = 0f
            context.obtainStyledAttributes(attrs, R.styleable.OutlinedTextView, defStyleAttr, 0).use { ta ->
                if (ta.hasValue(R.styleable.OutlinedTextView_otv_outlineColor)) {
                    explicitColor = ta.getColor(R.styleable.OutlinedTextView_otv_outlineColor, darkStrokeColor)
                }
                widthPx = ta.getDimension(R.styleable.OutlinedTextView_otv_outlineWidth, widthPx)
                scale = ta.getFloat(R.styleable.OutlinedTextView_otv_outlineScale, scale)
            }
            return TextContour(explicitColor, darkStrokeColor, lightStrokeColor, widthPx, scale)
        }
    }
}
