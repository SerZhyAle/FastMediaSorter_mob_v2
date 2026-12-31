package com.sza.fastmediasorter.ui.calculator.helpers

import android.content.Context
import android.text.SpannableString
import android.text.Spanned
import android.text.TextPaint
import android.text.style.AbsoluteSizeSpan
import android.util.TypedValue
import android.view.View
import com.google.android.material.button.MaterialButton
import com.sza.fastmediasorter.R
import kotlin.math.min
import kotlin.math.roundToInt

/** Line rounding is per line, so two fitted lines can come out a pixel or two taller than the sum. */
private const val ROUNDING_SLACK_PX = 2f

internal data class KeyHintMetrics(
    val symbolSizePx: Float,
    val minSymbolSizePx: Float,
    val hintSizePx: Float,
    val hintWidthPx: Float,
    /** Line height over text size for the key's typeface. */
    val lineRatio: Float,
)

/**
 * The symbol size that lets both lines show whole, or null when the key cannot carry the caption: it is
 * wider than the key, or the symbol would have to shrink too far. A side that is not positive belongs to
 * a key not laid out yet and is not judged.
 */
internal fun hintedSymbolSize(metrics: KeyHintMetrics, freeWidthPx: Int, freeHeightPx: Int): Float? {
    val symbolSizePx = if (freeHeightPx > 0) {
        min(metrics.symbolSizePx, (freeHeightPx - ROUNDING_SLACK_PX) / metrics.lineRatio - metrics.hintSizePx)
    } else {
        metrics.symbolSizePx
    }
    val hintIsWhole = freeWidthPx <= 0 || metrics.hintWidthPx <= freeWidthPx
    return symbolSizePx.takeIf { hintIsWhole && it >= metrics.minSymbolSizePx }
}

/**
 * S1719: writes a key's own symbol and, under it in small type, what a long press does.
 *
 * Rendered into the button's text rather than added as a second view in the layouts: a key is one
 * `MaterialButton` cell of a `GridLayout`, so a separate label would mean wrapping seventeen cells
 * in two layout files and re-deriving their column weights and touch targets. Writing the hint
 * here also means portrait and landscape cannot disagree - there is nothing to keep in step.
 */
internal class CalculatorKeyHintManager(private val context: Context) {

    private val listeners = mutableListOf<Pair<MaterialButton, View.OnLayoutChangeListener>>()

    fun show(key: MaterialButton, hint: CalculatorLongPressMap.Hint) {
        val hintText = when (hint) {
            is CalculatorLongPressMap.Hint.Notation -> hint.text
            is CalculatorLongPressMap.Hint.Word -> context.getString(hint.res)
        }
        val symbol = key.text?.toString().orEmpty().substringBefore('\n')
        key.maxLines = HINT_KEY_MAX_LINES
        key.includeFontPadding = false
        // Weighted rows (landscape, large mode) give the key its size only at layout time.
        val listener = View.OnLayoutChangeListener {
                _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) {
                key.post { fit(key, symbol, hintText) }
            }
        }
        key.addOnLayoutChangeListener(listener)
        listeners += key to listener
        fit(key, symbol, hintText)
    }

    fun release() {
        listeners.forEach { (key, listener) -> key.removeOnLayoutChangeListener(listener) }
        listeners.clear()
    }

    /**
     * Shrinks the symbol until both lines fit the key, and drops the hint when it cannot show whole: a
     * caption cut to a few pixels or letters reads as dirt on the key.
     */
    private fun fit(key: MaterialButton, symbol: String, hintText: String) {
        // Sized from the shared key text size, not from the key's own: the plus key's glyph is larger than
        // the others', and a span relative to it made "Копировать" wider than the key.
        val hintSizePx = (context.resources.getDimension(R.dimen.calculator_button_text_size) * HINT_TEXT_SCALE)
            .roundToInt()
        val fontMetrics = key.paint.fontMetrics
        val metrics = KeyHintMetrics(
            symbolSizePx = key.textSize,
            minSymbolSizePx = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_SP,
                MIN_HINTED_SYMBOL_SP,
                context.resources.displayMetrics,
            ),
            hintSizePx = hintSizePx.toFloat(),
            hintWidthPx = TextPaint(key.paint).apply { textSize = hintSizePx.toFloat() }.measureText(hintText),
            lineRatio = (fontMetrics.descent - fontMetrics.ascent) / key.textSize,
        )
        val symbolSizePx = hintedSymbolSize(
            metrics = metrics,
            freeWidthPx = key.width - key.paddingLeft - key.paddingRight,
            freeHeightPx = key.height - key.paddingTop - key.paddingBottom,
        )
        key.text = if (symbolSizePx == null) symbol else captioned(symbol, symbolSizePx.toInt(), hintText, hintSizePx)
    }

    private fun captioned(symbol: String, symbolSizePx: Int, hintText: String, hintSizePx: Int): CharSequence {
        val combined = SpannableString("$symbol\n$hintText")
        // The newline is sized with the symbol: left at the key's own size it keeps the first line that
        // tall and pushes the caption off a low key.
        combined.setSpan(
            AbsoluteSizeSpan(symbolSizePx, false),
            0,
            symbol.length + 1,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
        )
        combined.setSpan(
            AbsoluteSizeSpan(hintSizePx, false),
            symbol.length + 1,
            combined.length,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
        )
        return combined
    }

    private companion object {
        /** S1719: the hint reads as a caption under the key's symbol, not as a second symbol. */
        const val HINT_TEXT_SCALE = 0.42f

        /** Symbol line plus hint line - never more, so a re-bind cannot stack hints. */
        const val HINT_KEY_MAX_LINES = 2

        /** Below this the symbol loses more than the hint gives, so the hint is hidden instead. */
        const val MIN_HINTED_SYMBOL_SP = 18f
    }
}
