package com.sza.fastmediasorter.ui.common.widget

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import com.google.android.material.card.MaterialCardView
import com.sza.fastmediasorter.R
import com.google.android.material.R as MaterialR

/** Draws the required D-pad focus ring after MaterialCardView draws its clickable foreground. */
class FocusMaterialCardView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = MaterialR.attr.materialCardViewStyle,
) : MaterialCardView(context, attrs, defStyleAttr) {

    private val focusColor = ContextCompat.getColor(context, R.color.focus_button_stroke)

    private val focusRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = focusColor
        strokeWidth = resources.getDimension(R.dimen.focus_decoration_stroke_width)
        style = Paint.Style.STROKE
    }

    private val focusFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ColorUtils.setAlphaComponent(focusColor, FOCUS_FILL_ALPHA)
        style = Paint.Style.FILL
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: android.graphics.Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        invalidate()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        invalidate()
    }

    override fun onDrawForeground(canvas: Canvas) {
        super.onDrawForeground(canvas)
        val hasActiveFocus = isFocused && hasWindowFocus()
        if (!hasActiveFocus || width == 0 || height == 0) return

        val inset = focusRingPaint.strokeWidth / HALF_STROKE_DIVISOR
        val cornerRadius = (radius - inset).coerceAtLeast(0f)
        canvas.drawRoundRect(
            inset,
            inset,
            width - inset,
            height - inset,
            cornerRadius,
            cornerRadius,
            focusFillPaint,
        )
        canvas.drawRoundRect(
            inset,
            inset,
            width - inset,
            height - inset,
            cornerRadius,
            cornerRadius,
            focusRingPaint,
        )
    }

    private companion object {
        const val FOCUS_FILL_ALPHA = 38
        const val HALF_STROKE_DIVISOR = 2f
    }
}
