package com.sza.fastmediasorter.ui.player.helpers

import android.annotation.SuppressLint
import android.graphics.Typeface
import android.os.SystemClock
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.MotionEvent
import android.widget.ScrollView
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.color.MaterialColors
import com.sza.fastmediasorter.domain.lyrics.SyncedLyrics
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Renders line-timed lyrics into the lyrics sheet and keeps the line at the playback position
 * emphasised and in view. The ticker lives only between [start] and [stop] and only while the host is
 * started, so a hidden sheet costs nothing.
 */
class SyncedLyricsHighlighter(
    private val lifecycleOwner: LifecycleOwner,
    private val textView: () -> TextView,
    private val scrollView: () -> ScrollView?,
) {

    private var job: Job? = null
    private var text: SpannableString? = null
    private var ranges: List<IntRange> = emptyList()
    private var currentIndex = NO_LINE
    private var userScrollUntil = 0L
    private val boldSpan = StyleSpan(Typeface.BOLD)
    private var colorSpan: ForegroundColorSpan? = null

    fun start(header: String, lyrics: SyncedLyrics, positionMs: () -> Long?) {
        stop()
        val builder = StringBuilder(header)
        val lineRanges = ArrayList<IntRange>(lyrics.lines.size)
        lyrics.lines.forEach { line ->
            val startAt = builder.length
            builder.append(line.text)
            lineRanges += startAt until builder.length
            builder.append('\n')
        }
        val spannable = SpannableString(builder)
        text = spannable
        ranges = lineRanges
        val view = textView()
        colorSpan = ForegroundColorSpan(MaterialColors.getColor(view, androidx.appcompat.R.attr.colorPrimary))
        view.setText(spannable, TextView.BufferType.SPANNABLE)
        watchUserScroll()
        job = lifecycleOwner.lifecycleScope.launch {
            lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    positionMs()?.let { highlight(lyrics.lineIndexAt(it)) }
                    delay(TICK_MS)
                }
            }
        }
    }

    /** Stops the ticker without touching any View - safe from onDestroy. */
    fun cancelTicker() {
        job?.cancel()
        job = null
    }

    fun stop() {
        cancelTicker()
        text?.let { spannable ->
            spannable.removeSpan(boldSpan)
            colorSpan?.let { spannable.removeSpan(it) }
        }
        text = null
        ranges = emptyList()
        currentIndex = NO_LINE
        scrollView()?.setOnTouchListener(null)
    }

    private fun highlight(index: Int) {
        if (index == currentIndex) return
        currentIndex = index
        val spannable = text ?: return
        spannable.removeSpan(boldSpan)
        colorSpan?.let { spannable.removeSpan(it) }
        val range = ranges.getOrNull(index)
        if (range != null && !range.isEmpty()) {
            spannable.setSpan(boldSpan, range.first, range.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            colorSpan?.let { spannable.setSpan(it, range.first, range.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
        }
        val view = textView()
        view.invalidate()
        if (range != null && SystemClock.uptimeMillis() >= userScrollUntil) scrollToOffset(view, range.first)
    }

    private fun scrollToOffset(view: TextView, offset: Int) {
        val layout = view.layout ?: return
        val scroller = scrollView() ?: return
        val lineTop = layout.getLineTop(layout.getLineForOffset(offset))
        val target = (view.top + lineTop - scroller.height / CENTER_DIVISOR).coerceAtLeast(0)
        scroller.smoothScrollTo(0, target)
    }

    // A user reading ahead must not be dragged back to the current line by the next tick.
    @SuppressLint("ClickableViewAccessibility")
    private fun watchUserScroll() {
        scrollView()?.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN || event.actionMasked == MotionEvent.ACTION_MOVE) {
                userScrollUntil = SystemClock.uptimeMillis() + USER_SCROLL_HOLD_MS
            }
            false
        }
        scrollView()?.setOnGenericMotionListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_SCROLL) {
                userScrollUntil = SystemClock.uptimeMillis() + USER_SCROLL_HOLD_MS
            }
            false
        }
    }

    private companion object {
        const val TICK_MS = 250L
        const val USER_SCROLL_HOLD_MS = 4_000L
        const val NO_LINE = Int.MIN_VALUE
        const val CENTER_DIVISOR = 3
    }
}
