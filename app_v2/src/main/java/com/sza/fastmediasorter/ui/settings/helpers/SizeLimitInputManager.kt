package com.sza.fastmediasorter.ui.settings.helpers

import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import com.google.android.material.textfield.TextInputLayout
import com.sza.fastmediasorter.R

/**
 * Coordinates min/max file size inputs for settings fragments.
 *
 * Persisting on every keystroke while ignoring blank text caused backspacing `imageSizeMax` to
 * silently leave `1 KB` in DataStore (FMSAND-5797). This manager defers persistence until focus
 * loss, IME commit, or fragment pause, restores blank fields to their defaults, and rejects
 * invalid ranges (`max <= min` or numeric overflow) without overwriting stored settings.
 */
class SizeLimitInputManager(
    private val views: Views,
    private val config: Config,
    private val isUpdatingFromSettings: () -> Boolean,
    private val currentLimitsBytes: () -> Pair<Long, Long>,
    private val onCommitBytes: (minBytes: Long, maxBytes: Long) -> Unit,
) {

    data class Views(
        val minLayout: TextInputLayout,
        val minInput: EditText,
        val maxLayout: TextInputLayout,
        val maxInput: EditText,
    )

    data class Config(
        val unitBytes: Long,
        val defaultMinBytes: Long,
        val defaultMaxBytes: Long,
    )

    private var isApplyingText: Boolean = false
    private var clearErrorsWatcher: TextWatcher? = null

    sealed interface Resolution {
        data class Valid(val minBytes: Long, val maxBytes: Long) : Resolution
        data object MaxNotGreaterThanMin : Resolution
        data object InvalidNumber : Resolution
    }

    fun attach() {
        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (!isUpdatingFromSettings() && !isApplyingText) {
                    views.minLayout.error = null
                    views.maxLayout.error = null
                }
            }
        }
        clearErrorsWatcher = watcher
        views.minInput.addTextChangedListener(watcher)
        views.maxInput.addTextChangedListener(watcher)

        views.minInput.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) commitPending()
        }
        views.maxInput.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) commitPending()
        }

        val editorActionListener = android.widget.TextView.OnEditorActionListener { view, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_NEXT) {
                commitPending()
                return@OnEditorActionListener false
            }
            val isCommit = actionId == EditorInfo.IME_ACTION_DONE ||
                actionId == EditorInfo.IME_ACTION_GO ||
                event?.keyCode == KeyEvent.KEYCODE_ENTER
            if (!isCommit) return@OnEditorActionListener false
            commitPending()
            view.clearFocus()
            true
        }
        views.minInput.setOnEditorActionListener(editorActionListener)
        views.maxInput.setOnEditorActionListener(editorActionListener)
    }

    fun detach() {
        clearErrorsWatcher?.let { watcher ->
            views.minInput.removeTextChangedListener(watcher)
            views.maxInput.removeTextChangedListener(watcher)
        }
        clearErrorsWatcher = null
        views.minInput.onFocusChangeListener = null
        views.maxInput.onFocusChangeListener = null
        views.minInput.setOnEditorActionListener(null)
        views.maxInput.setOnEditorActionListener(null)
    }

    fun render(minBytes: Long, maxBytes: Long) {
        val minUnits = (minBytes / config.unitBytes).toString()
        val maxUnits = (maxBytes / config.unitBytes).toString()

        if (!views.minInput.hasFocus() && views.minInput.text?.toString() != minUnits) {
            setTextSilently(views.minInput, minUnits)
        }
        if (!views.maxInput.hasFocus() && views.maxInput.text?.toString() != maxUnits) {
            setTextSilently(views.maxInput, maxUnits)
        }
        if (!views.minInput.hasFocus() && !views.maxInput.hasFocus()) {
            views.minLayout.error = null
            views.maxLayout.error = null
        }
    }

    fun commitPending() {
        if (isUpdatingFromSettings() || isApplyingText) return
        val resolution = resolve(
            minText = views.minInput.text?.toString().orEmpty(),
            maxText = views.maxInput.text?.toString().orEmpty(),
            defaultMinBytes = config.defaultMinBytes,
            defaultMaxBytes = config.defaultMaxBytes,
            unitBytes = config.unitBytes,
        )
        when (resolution) {
            is Resolution.Valid -> {
                views.minLayout.error = null
                views.maxLayout.error = null
                val normalizedMin = (resolution.minBytes / config.unitBytes).toString()
                val normalizedMax = (resolution.maxBytes / config.unitBytes).toString()
                if (views.minInput.text?.toString() != normalizedMin) {
                    setTextSilently(views.minInput, normalizedMin)
                }
                if (views.maxInput.text?.toString() != normalizedMax) {
                    setTextSilently(views.maxInput, normalizedMax)
                }
                val (currentMin, currentMax) = currentLimitsBytes()
                // Compared in whole units, as shown: an imported limit that is no whole unit must not be
                // rounded down only because the screen was opened and left.
                if (normalizedMin != (currentMin / config.unitBytes).toString() ||
                    normalizedMax != (currentMax / config.unitBytes).toString()
                ) {
                    onCommitBytes(resolution.minBytes, resolution.maxBytes)
                }
            }
            Resolution.MaxNotGreaterThanMin,
            Resolution.InvalidNumber -> {
                views.maxLayout.error = views.maxLayout.context.getString(
                    R.string.settings_size_limit_error_max_must_exceed_min
                )
            }
        }
    }

    private fun setTextSilently(input: EditText, value: String) {
        isApplyingText = true
        try {
            input.setText(value)
        } finally {
            isApplyingText = false
        }
    }

    companion object {
        fun resolve(
            minText: String,
            maxText: String,
            defaultMinBytes: Long,
            defaultMaxBytes: Long,
            unitBytes: Long,
        ): Resolution {
            require(unitBytes > 0L) { "unitBytes must be positive" }
            val minTrimmed = minText.trim()
            val maxTrimmed = maxText.trim()

            val minBytes = if (minTrimmed.isEmpty()) {
                defaultMinBytes
            } else {
                parseUnitsToBytes(minTrimmed, unitBytes)
            }
            val maxBytes = if (maxTrimmed.isEmpty()) {
                defaultMaxBytes
            } else {
                parseUnitsToBytes(maxTrimmed, unitBytes)
            }

            return when {
                minBytes == null || maxBytes == null -> Resolution.InvalidNumber
                minBytes < 0L || maxBytes <= 0L || maxBytes <= minBytes -> Resolution.MaxNotGreaterThanMin
                else -> Resolution.Valid(minBytes = minBytes, maxBytes = maxBytes)
            }
        }

        private fun parseUnitsToBytes(text: String, unitBytes: Long): Long? {
            val units = text.toLongOrNull()
            return if (units == null || units < 0L || units > Long.MAX_VALUE / unitBytes) {
                null
            } else {
                units * unitBytes
            }
        }
    }
}
