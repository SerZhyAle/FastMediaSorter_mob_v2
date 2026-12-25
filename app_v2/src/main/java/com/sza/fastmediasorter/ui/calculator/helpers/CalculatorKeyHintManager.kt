package com.sza.fastmediasorter.ui.calculator.helpers

import android.content.Context
import android.text.SpannableString
import android.text.Spanned
import android.text.style.AbsoluteSizeSpan
import android.util.TypedValue
import android.view.View
import com.google.android.material.button.MaterialButton
import com.sza.fastmediasorter.R
import kotlin.math.min
import kotlin.math.roundToInt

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
        // Weighted rows (landscape, large mode) give the key its height only at layout time.
        val listener = View.OnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop) key.post { fit(key, symbol, hintText) }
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
     * Shrinks the symbol until both lines fit the key, and drops the hint when that would leave the symbol
     * too small: a caption cut to a few pixels reads as dirt on the key.
     */
    private fun fit(key: MaterialButton, symbol: String, hintText: String) {
        // Sized from the shared key text size, not from the key's own: the plus key's glyph is larger than
        // the others', and a span relative to it made "Копировать" wider than the key.
        val hintSizePx = context.resources.getDimension(R.dimen.calculator_button_text_size) * HINT_TEXT_SCALE
        val metrics = key.paint.fontMetrics
        val lineRatio = (metrics.descent - metrics.ascent) / key.textSize
        val symbolSizePx = if (key.height > 0) {
            min(key.textSize, (key.height - key.paddingTop - key.paddingBottom) / lineRatio - hintSizePx)
        } else {
            key.textSize
        }
        val minSymbolSizePx = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP,
            MIN_HINTED_SYMBOL_SP,
            context.resources.displayMetrics,
        )
        if (symbolSizePx < minSymbolSizePx) {
            key.text = symbol
            return
        }
        val combined = SpannableString("$symbol\n$hintText")
        combined.setSpan(
            AbsoluteSizeSpan(symbolSizePx.toInt(), false),
            0,
            symbol.length,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
        )
        combined.setSpan(
            AbsoluteSizeSpan(hintSizePx.roundToInt(), false),
            symbol.length + 1,
            combined.length,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
        )
        key.text = combined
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
