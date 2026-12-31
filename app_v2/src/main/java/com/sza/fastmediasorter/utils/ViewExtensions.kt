package com.sza.fastmediasorter.utils

import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Color
import android.graphics.Rect
import android.os.Build
import android.text.SpannableString
import android.text.Spanned
import android.text.TextPaint
import android.text.TextUtils
import android.text.style.AbsoluteSizeSpan
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.TextView
import androidx.annotation.AttrRes
import androidx.annotation.DimenRes
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.content.ContextCompat
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnPreDraw
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import com.google.android.material.color.MaterialColors
import com.sza.fastmediasorter.R
import java.text.BreakIterator
import kotlin.math.ceil

/**
 * Extension functions for View interactions
 */

/**
 * Set badge text for a view that has a sibling TextView with id R.id.tvFilterBadge
 * Intended for use with ImageButtons wrapped in FrameLayout with a badge TextView
 */
fun View.setBadgeText(text: String?) {
    val parentGroup = parent as? ViewGroup ?: return
    // Specific logic for filter badge as per layout structure
    val badge = parentGroup.findViewById<TextView>(R.id.tvFilterBadge)
    if (badge != null) {
        if (text.isNullOrEmpty() || text == "0") {
            badge.isVisible = false
            badge.text = ""
        } else {
            badge.isVisible = true
            badge.text = text
        }
    }
}

/**
 * Clear badge for a view
 */
fun View.clearBadge() {
    setBadgeText(null)
}

/**
 * Returns the status bar height in pixels.
 *
 * Three-tier fallback for OEM Android 8.x (API 26/27) devices where
 * WindowInsetsCompat.Type.statusBars() may report 0 despite a visible status bar:
 * 1. Modern typed API (correct on API 30+ and well-behaved OEMs).
 * 2. Deprecated systemWindowInsetTop (broader OEM compatibility on API 20-29).
 * 3. System resource "status_bar_height" (always available, OEM-independent).
 */
@Suppress("DEPRECATION")
fun WindowInsetsCompat.getStatusBarHeightSafe(resources: Resources): Int {
    val fromType = getInsets(WindowInsetsCompat.Type.statusBars()).top
    if (fromType > 0) return fromType
    val fromSystemWindow = systemWindowInsetTop
    if (fromSystemWindow > 0) return fromSystemWindow
    val resourceId = resources.getIdentifier("status_bar_height", "dimen", "android")
    return if (resourceId > 0) resources.getDimensionPixelSize(resourceId) else 0
}

/** Android's compact height class: a phone in landscape. */
private const val SHORT_WINDOW_HEIGHT_DP = 480

fun Resources.isShortWindow(): Boolean = configuration.screenHeightDp < SHORT_WINDOW_HEIGHT_DP

/**
 * True while a search is typed on a window so short that the screen chrome and the keyboard together
 * leave no room for a single result, so the chrome has to give way.
 */
fun Resources.isShortWindowSearchTyping(searchOpen: Boolean, imeBottom: Int): Boolean =
    searchOpen && imeBottom > 0 && isShortWindow()

/** Lines a screen header or notice keeps while folded on a cramped window. */
private const val FOLDED_CHROME_LINES = 2

/**
 * On a window that is short for its text size (large font, or a phone in landscape) keeps a header or
 * notice folded so the content below keeps its height. A tap on cut text shows all of it; the next tap
 * folds it again and runs [action]. The caller holds [expanded] because every redraw binds again.
 */
fun TextView.bindFoldableText(expanded: Boolean, action: (() -> Unit)?, onExpandedChange: (Boolean) -> Unit) {
    val config = resources.configuration
    val cramped = config.screenHeightDp / config.fontScale.coerceAtLeast(1f) < SHORT_WINDOW_HEIGHT_DP
    val folded = cramped && !expanded
    maxLines = if (folded) FOLDED_CHROME_LINES else Int.MAX_VALUE
    ellipsize = if (folded) TextUtils.TruncateAt.END else null
    val interactive = cramped || action != null
    foreground = if (interactive) ContextCompat.getDrawable(context, R.drawable.focus_button_background) else null
    setOnClickListener {
        val unfold = folded && isEllipsized()
        if (cramped && unfold != expanded) {
            onExpandedChange(unfold)
            bindFoldableText(unfold, action, onExpandedChange)
        }
        if (!unfold) action?.invoke()
    }
    // Set after the listener: setOnClickListener forces the view clickable.
    isClickable = interactive
    isFocusable = interactive
}

private fun TextView.isEllipsized(): Boolean {
    val laidOut = layout ?: return false
    return laidOut.lineCount > 0 && laidOut.getEllipsisCount(laidOut.lineCount - 1) > 0
}

fun Window.setStatusBarHidden(hidden: Boolean) {
    val controller = WindowCompat.getInsetsController(this, decorView)
    if (hidden) {
        controller.hide(WindowInsetsCompat.Type.statusBars())
    } else {
        controller.show(WindowInsetsCompat.Type.statusBars())
    }
}

/**
 * Keep important content and action targets inside system-bar safe bounds.
 *
 * Android 15 forces edge-to-edge for targetSdk 35, so ordinary form screens must
 * apply these insets even when they do not explicitly opt into fullscreen UI.
 *
 * Insets are passed through (not consumed) so sibling views in the same window still
 * receive them. [onApplied] reports the per-edge inset deltas that were added on top of
 * the captured base padding (0 for any disabled edge); callers use it for diagnostics.
 *
 * S1087: [useStatusBarHeightFallback] exists for the one screen that hides the status bar on purpose.
 * The fallback in [getStatusBarHeightSafe] guesses the bar's height from the platform resource when the
 * inset reads 0, which protects screens that would otherwise slide under a bar the window has not
 * measured yet - but for a surface that just removed the bar it reserves a band for something that is
 * no longer there, so the removal looks like it did nothing. Pass false only when the caller controls
 * the bar's visibility itself.
 *
 * The base padding is captured on the FIRST call for a given view and reused by every later one, so
 * re-applying with a different edge mask - a surface that hands the status area back and forth, say -
 * recomputes from the bare view instead of stacking one inset on top of the one it added last time
 * (S1766 regression: the launcher desktop lost a navigation bar's height on every foreground return).
 * Re-applying only to pick up a changed inset still needs no call at all: the registered listener does
 * it, and `ViewCompat.requestApplyInsets` asks for a fresh dispatch.
 *
 * S2667: [suspendWhile] lets a caller sit out an inset episode it starts and ends itself. A padding
 * change requests a layout pass over the whole subtree, and on the launcher desktop that single pass
 * was measured at 1.53 s of a 1.555 s frame - so hiding the system bars for a full-screen black overlay
 * cost a visible freeze on the way in and another on the way out. Skipping the recompute is safe only
 * for an episode that restores the insets it changed, because nothing re-applies afterwards: the
 * padding left standing is the one the view already had.
 */
fun View.applySystemBarInsetPadding(
    applyLeft: Boolean = true,
    applyTop: Boolean = true,
    applyRight: Boolean = true,
    applyBottom: Boolean = true,
    useStatusBarHeightFallback: Boolean = true,
    suspendWhile: (() -> Boolean)? = null,
    onApplied: ((left: Int, top: Int, right: Int, bottom: Int) -> Unit)? = null,
) {
    val base = systemBarInsetBasePadding()
    val baseLeft = base.left
    val baseTop = base.top
    val baseRight = base.right
    val baseBottom = base.bottom

    fun apply(insets: WindowInsetsCompat) {
        val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
        val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
        val left = if (applyLeft) maxOf(systemBars.left, cutout.left) else 0
        val top = if (applyTop) {
            val statusBarTop = if (useStatusBarHeightFallback) {
                insets.getStatusBarHeightSafe(resources)
            } else {
                systemBars.top
            }
            maxOf(systemBars.top, cutout.top, statusBarTop)
        } else {
            0
        }
        val right = if (applyRight) maxOf(systemBars.right, cutout.right) else 0
        val bottom = if (applyBottom) maxOf(systemBars.bottom, cutout.bottom) else 0
        updatePadding(
            left = baseLeft + left,
            top = baseTop + top,
            right = baseRight + right,
            bottom = baseBottom + bottom,
        )
        onApplied?.invoke(left, top, right, bottom)
    }

    ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
        if (suspendWhile?.invoke() != true) apply(insets)
        insets
    }
    ViewCompat.getRootWindowInsets(this)?.let(::apply) ?: ViewCompat.requestApplyInsets(this)
}

/**
 * Left and right padding that keeps content off a side navigation bar and the cutout. A side bar can be
 * drawn while the window reports it hidden (transient show), so its strip is reserved regardless.
 */
fun View.applyReservedSideBarPadding() {
    val base = systemBarInsetBasePadding()

    fun apply(insets: WindowInsetsCompat) {
        val bars = insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.navigationBars())
        val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
        updatePadding(
            left = base.left + maxOf(bars.left, cutout.left),
            right = base.right + maxOf(bars.right, cutout.right),
        )
    }

    ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
        apply(insets)
        insets
    }
    ViewCompat.getRootWindowInsets(this)?.let(::apply) ?: ViewCompat.requestApplyInsets(this)
}

/**
 * [applySystemBarInsetPadding] for a form whose bottom has to stay above the keyboard (S5056).
 *
 * Edge to edge, the window no longer resizes for the keyboard on API 30+ even with `adjustResize`, so
 * system-bar padding alone leaves the bottom of the form under the keys and a tap there reaches a key.
 * The bottom padding is the larger of the system-bar, cutout and keyboard insets: the keyboard already
 * covers the navigation bar, so the two are never added. Below API 30 the platform still resizes the
 * window itself, and counting the keyboard here as well would shrink the form twice.
 */
fun View.applySystemBarAndKeyboardInsetPadding() {
    val base = systemBarInsetBasePadding()
    val barTypes = WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()

    fun apply(insets: WindowInsetsCompat) {
        val bars = insets.getInsets(barTypes)
        val keyboard = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
        } else {
            0
        }
        updatePadding(
            left = base.left + bars.left,
            top = base.top + maxOf(bars.top, insets.getStatusBarHeightSafe(resources)),
            right = base.right + bars.right,
            bottom = base.bottom + maxOf(bars.bottom, keyboard),
        )
    }

    ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
        apply(insets)
        insets
    }
    ViewCompat.getRootWindowInsets(this)?.let(::apply) ?: ViewCompat.requestApplyInsets(this)
}

/**
 * Sets the status and navigation bar icon shade for a screen that does NOT draw behind the bars (S4703).
 *
 * Without edge-to-edge the bars' transparent theme color shows the window background through them, and
 * the platform default icon shade is light - invisible on the white day-theme background. The shade
 * follows `android:colorBackground`: the themes set it to the same value as the window background, which
 * itself may be a drawable with no single luminance. Edge-to-edge screens must not call this: their bars
 * sit over app content and `enableEdgeToEdge()` already picks the shade.
 */
fun Activity.matchSystemBarIconsToBackground() {
    window.matchSystemBarIconsToBackground(android.R.attr.colorBackground)
}

/**
 * Sets the status and navigation bar icon shade on a [Window] from its resolved [backgroundAttr] (S4703, S4962).
 *
 * Full-screen dialog windows (`windowIsFloating = false`) own a separate [Window] that does not inherit
 * the host activity's `enableEdgeToEdge()` or `WindowInsetsController` appearance, leaving status bar
 * icons white on light-theme surfaces unless the dialog window applies its own icon shade.
 */
fun Window.matchSystemBarIconsToBackground(
    @AttrRes backgroundAttr: Int = android.R.attr.colorBackground,
) {
    val background = MaterialColors.getColor(context, backgroundAttr, Color.WHITE)
    val darkIcons = MaterialColors.isColorLight(background)
    WindowCompat.getInsetsController(this, decorView).apply {
        isAppearanceLightStatusBars = darkIcons
        isAppearanceLightNavigationBars = darkIcons
    }
}

/**
 * Sets the status bar icon shade from the header drawn behind the bar (S5025).
 *
 * `enableEdgeToEdge()` and the platform default follow the night mode, so a light lilac header in a dark
 * theme got white icons and a dark blue one in a light theme got grey icons. Only the status bar is
 * touched: the navigation bar sits over the screen body, whose shade [matchSystemBarIconsToBackground] owns.
 */
fun Window.matchStatusBarIconsToHeader(
    @AttrRes headerAttr: Int = androidx.appcompat.R.attr.colorPrimary,
) {
    val header = MaterialColors.getColor(context, headerAttr, Color.WHITE)
    val darkIcons = MaterialColors.isColorLight(header)
    WindowCompat.getInsetsController(this, decorView).isAppearanceLightStatusBars = darkIcons
}

fun Activity.matchStatusBarIconsToHeader() {
    window.matchStatusBarIconsToHeader()
}

/**
 * Keeps a top/end-anchored overlay clear of the status bar, landscape navigation bar and display
 * cutout by growing its top and end margins.
 *
 * For a button that floats over an edge-to-edge media surface: the margins written in the layout count
 * from the window edges, so while the status bar or a side navigation bar is visible the button sits
 * inside the bar's band, where a tap never reaches it. Insets are read from the typed insets only -
 * never through [getStatusBarHeightSafe], whose resource-height fallback would reserve a band for a
 * bar that is hidden (S1087). The listener re-runs on every dispatch, which is how the margins follow
 * the bars in and out of immersive mode.
 *
 * The margins written in the layout are remembered on the view at the first call and every later call
 * measures from them, so calling this twice cannot stack the inset. [ConstraintLayout.LayoutParams]
 * gone margins move with the plain margins when set (`>= 0`) because a button anchored to a GONE
 * sibling is positioned by them instead.
 */
fun View.applyTopSystemBarInsetMargin(reserveHiddenSideBars: Boolean = false) {
    val base = topInsetBaseMargin() ?: return

    fun apply(insets: WindowInsetsCompat) {
        val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
        val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
        val topInset = maxOf(systemBars.top, cutout.top)
        val sideBars = if (reserveHiddenSideBars) {
            insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.navigationBars())
        } else {
            systemBars
        }
        val endInset = if (layoutDirection == View.LAYOUT_DIRECTION_RTL) {
            maxOf(sideBars.left, cutout.left)
        } else {
            maxOf(sideBars.right, cutout.right)
        }
        val params = layoutParams as? ViewGroup.MarginLayoutParams ?: return
        val constraintParams = params as? ConstraintLayout.LayoutParams
        val targetTop = base.top + topInset
        val targetEnd = base.end + endInset
        val targetGoneTop = if (base.goneTop >= 0) base.goneTop + topInset else base.goneTop
        val targetGoneEnd = if (base.goneEnd >= 0) base.goneEnd + endInset else base.goneEnd
        val unchanged = params.topMargin == targetTop &&
            params.marginEnd == targetEnd &&
            (
                constraintParams == null ||
                    (
                        constraintParams.goneTopMargin == targetGoneTop &&
                            constraintParams.goneEndMargin == targetGoneEnd
                        )
                )
        if (unchanged) return
        params.topMargin = targetTop
        params.marginEnd = targetEnd
        constraintParams?.goneTopMargin = targetGoneTop
        constraintParams?.goneEndMargin = targetGoneEnd
        layoutParams = params
    }

    ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
        apply(insets)
        insets
    }
    ViewCompat.getRootWindowInsets(this)?.let(::apply) ?: ViewCompat.requestApplyInsets(this)
}

private data class TopInsetBaseMargin(
    val top: Int,
    val goneTop: Int,
    val end: Int,
    val goneEnd: Int,
)

/** The view's top and end margins as the layout declared them, or null when it has no margin parameters. */
private fun View.topInsetBaseMargin(): TopInsetBaseMargin? {
    val remembered = getTag(R.id.topInsetBaseMargin) as? TopInsetBaseMargin
    val params = layoutParams as? ViewGroup.MarginLayoutParams
    return remembered ?: params?.let {
        val constraintParams = it as? ConstraintLayout.LayoutParams
        val goneTop = constraintParams?.goneTopMargin ?: 0
        val goneEnd = constraintParams?.goneEndMargin ?: 0
        TopInsetBaseMargin(it.topMargin, goneTop, it.marginEnd, goneEnd).also { base ->
            setTag(R.id.topInsetBaseMargin, base)
        }
    }
}

/**
 * Shrinks the text until its widest unbreakable run fits on one line, never below [minTextSizePx].
 *
 * A size chosen without the view's width lets the line breaker split a word in the middle once that
 * word is wider than the line ("Download" / "s"); `maxLines` caps the line count but does not prevent
 * the split. The runs are the line breaker's own break opportunities, so "Pictures/Holiday" may still
 * wrap after the slash.
 *
 * Install once per view: the check re-runs on every layout, because the first layout is not the last -
 * a dialog window is laid out at one width and then resized, so a one-shot check fitted the text to a
 * width the button no longer had. The shrink itself waits for pre-draw: a size change made during a
 * RecyclerView layout pass has its re-measure swallowed, which left a one-line name in a two-line box.
 * It only ever shrinks; a caller that resets the size on rebind gets a fresh fit from that size.
 * The listener compares by value, so a repeated call replaces the previous one instead of stacking.
 *
 * Never install it on a view whose container sets the text size itself, such as a Material tab label:
 * use [keepTabLabelOnOneLine] there.
 */
fun TextView.keepLongestWordOnOneLine(minTextSizePx: Float) = installFitter(minTextSizePx, FitTarget.WORD)

/**
 * [keepLongestWordOnOneLine] for the built-in label of a Material tab, whose text size belongs to the tab.
 *
 * `TabView.onMeasure` writes the tab text size back whenever the label carries another one, and outside
 * `MODE_FIXED` nothing stops it. Shrinking the label's own size there never settles: every layout restores the
 * size, every fit shrinks it again, and the window redraws at the full frame rate for as long as it is open -
 * only in a language whose label is too wide, so an English run never shows it. A span changes the drawn size
 * and leaves the view's own size alone, so the two have nothing to disagree about.
 */
fun TextView.keepTabLabelOnOneLine(minTextSizePx: Float) = installFitter(minTextSizePx, FitTarget.TAB_LABEL)

private fun TextView.installFitter(minTextSizePx: Float, target: FitTarget) {
    val fitter = TextWidthFitter(minTextSizePx, target)
    removeOnLayoutChangeListener(fitter)
    addOnLayoutChangeListener(fitter)
}

private enum class FitTarget { WORD, TAB_LABEL, HINT }

private data class TextWidthFitter(
    val minTextSizePx: Float,
    val target: FitTarget,
) : View.OnLayoutChangeListener {
    override fun onLayoutChange(
        view: View,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        oldLeft: Int,
        oldTop: Int,
        oldRight: Int,
        oldBottom: Int,
    ) {
        view.doOnPreDraw {
            val textView = view as? TextView ?: return@doOnPreDraw
            when (target) {
                FitTarget.WORD -> textView.shrinkLongestWordToWidth(minTextSizePx)
                FitTarget.TAB_LABEL -> textView.spanLongestWordToWidth(minTextSizePx)
                FitTarget.HINT -> textView.shrinkHintToWidth(minTextSizePx)
            }
        }
    }
}

private fun TextView.shrinkLongestWordToWidth(minTextSizePx: Float) {
    val available = width - totalPaddingLeft - totalPaddingRight
    if (available <= 0 || textSize <= minTextSizePx) return
    val size = longestWordFitSize(textSize, minTextSizePx, available)
    if (size < textSize) setTextSize(TypedValue.COMPLEX_UNIT_PX, size)
}

private fun TextView.spanLongestWordToWidth(minTextSizePx: Float) {
    val available = width - totalPaddingLeft - totalPaddingRight
    val label = text
    // The label wraps its content, so once fitted it is only as wide as the fitted word: the check has to start
    // from the size already drawn, or each pass would shrink the word again down to the floor.
    val drawnSize = (label as? Spanned)
        ?.getSpans(0, label.length, AbsoluteSizeSpan::class.java)
        ?.firstOrNull()
        ?.size
        ?.toFloat()
        ?: textSize
    if (available <= 0 || drawnSize <= minTextSizePx) return
    // A tab with an icon has one line, where a label the breaker could split ("S/FTP") is cut instead.
    val size = longestWordFitSize(drawnSize, minTextSizePx, available, wholeText = maxLines == 1)
    if (size < drawnSize) {
        text = SpannableString(label.toString()).apply {
            setSpan(AbsoluteSizeSpan(size.toInt()), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }
}

/** The largest size from [fromPx] down to [minPx] at which the widest unbreakable run fits [available]. */
private fun TextView.longestWordFitSize(
    fromPx: Float,
    minPx: Float,
    available: Int,
    wholeText: Boolean = false,
): Float {
    val probe = TextPaint(paint)
    // A bold span draws the word wider than the view's own paint measures it.
    (text as? Spanned)?.getSpans(0, text.length, StyleSpan::class.java)?.forEach { it.updateMeasureState(probe) }
    var size = fromPx
    probe.textSize = size
    fun widest() = if (wholeText) probe.measureText(text.toString()) else probe.widestUnbreakableRun(text)
    while (size > minPx && widest() > available) {
        size = (size - 1f).coerceAtLeast(minPx)
        probe.textSize = size
    }
    return size
}

/**
 * Shrinks the hint until it fits the field on one line, never below [minTextSizePx] (S5045).
 *
 * A hint never wraps, so at a large system font scale a one-line field cuts it ("Search system paramet..")
 * while the field width stays. The shrink re-checks on every layout and waits for pre-draw, for the reasons
 * given at [keepLongestWordOnOneLine]; it only ever shrinks, and it shrinks the typed text with the hint
 * because both share the field's text size. The listener compares by value, so a repeated call replaces
 * the previous one instead of stacking.
 */
fun TextView.keepHintOnOneLine(minTextSizePx: Float) = installFitter(minTextSizePx, FitTarget.HINT)

private fun TextView.shrinkHintToWidth(minTextSizePx: Float) {
    val hintText = hint?.toString().orEmpty()
    val available = width - totalPaddingLeft - totalPaddingRight
    if (hintText.isEmpty() || available <= 0 || textSize <= minTextSizePx) return
    val probe = TextPaint(paint)
    var size = textSize
    while (size > minTextSizePx && probe.measureText(hintText) > available) {
        size = (size - 1f).coerceAtLeast(minTextSizePx)
        probe.textSize = size
    }
    if (size < textSize) setTextSize(TypedValue.COMPLEX_UNIT_PX, size)
}

/** Width in px of the widest run of [text] the line breaker cannot split, at this view's text size. */
internal fun TextView.widestUnbreakableRunPx(text: CharSequence): Float = TextPaint(paint).widestUnbreakableRun(text)

private fun TextPaint.widestUnbreakableRun(text: CharSequence): Float {
    val source = text.toString()
    val breaker = BreakIterator.getLineInstance().apply { setText(source) }
    var widest = 0f
    var start = breaker.first()
    var end = breaker.next()
    while (end != BreakIterator.DONE) {
        widest = maxOf(widest, measureText(source.substring(start, end).trimEnd()))
        start = end
        end = breaker.next()
    }
    return widest
}

/**
 * The narrowest width the text can wrap into without a word being split, padding included (S4788).
 *
 * Read off the paint and the current text, never by measuring the view, so a width cap a layout already
 * put on the view does not feed back into a decision that is derived from this value.
 */
fun TextView.widestUnbreakableRunPx(): Int =
    ceil(paint.widestUnbreakableRun(text)).toInt() + compoundPaddingLeft + compoundPaddingRight

/**
 * A size floor that must not grow with the system font scale (S4788).
 *
 * `getDimension` of an `sp` dimen is multiplied by the font scale, so at 2.0 a "tiny" floor is twice as
 * large and a fixed-width control would stop shrinking above the width its word needs. An `sp` value is
 * read as the same number of `dp`; any other unit has no font scale to ignore and is returned as it is.
 */
fun Resources.dimenIgnoringFontScale(@DimenRes id: Int): Float {
    val value = TypedValue()
    getValue(id, value, true)
    if (value.type != TypedValue.TYPE_DIMENSION || value.complexUnit != TypedValue.COMPLEX_UNIT_SP) {
        return getDimension(id)
    }
    val number = TypedValue.complexToFloat(value.data)
    return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, number, displayMetrics)
}

/**
 * The view's padding as it stood before any inset was added to it, remembered on the view itself.
 *
 * Read on every [applySystemBarInsetPadding] call and written only by the first one: the padding the
 * later calls see is the previous call's own output, and measuring from that is what turns a repeated
 * application into a compounding one.
 */
private fun View.systemBarInsetBasePadding(): Rect {
    val remembered = getTag(R.id.systemBarInsetBasePadding) as? Rect
    if (remembered != null) {
        return remembered
    }
    return Rect(paddingLeft, paddingTop, paddingRight, paddingBottom)
        .also { setTag(R.id.systemBarInsetBasePadding, it) }
}

/**
 * True when running on an Android TV / Google TV / Fire TV device (Leanback feature or TV UI mode).
 * Mirrors [com.sza.fastmediasorter.core.ui.BaseActivity.isTvDevice] for views outside a BaseActivity.
 */
fun Context.isTvOverscanDevice(): Boolean {
    val isTvUiMode = (resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK) ==
        Configuration.UI_MODE_TYPE_TELEVISION
    return isTvUiMode || packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
}

/**
 * 5% TV overscan safe-area insets (48dp horizontal, 27dp vertical on 960x540dp TV viewports).
 * Returns [Insets.NONE] on non-TV devices so phones, tablets and VR layouts stay untouched.
 */
fun Context.tvOverscanInsets(isTv: Boolean = isTvOverscanDevice()): Insets {
    if (!isTv) return Insets.NONE
    return resolveTvOverscanInsets(
        isTv = true,
        horizontalPx = resources.getDimensionPixelSize(R.dimen.tv_overscan_horizontal),
        verticalPx = resources.getDimensionPixelSize(R.dimen.tv_overscan_vertical),
    )
}

internal fun resolveTvOverscanInsets(isTv: Boolean, horizontalPx: Int, verticalPx: Int): Insets {
    if (!isTv) return Insets.NONE
    val horizontal = horizontalPx.coerceAtLeast(0)
    val vertical = verticalPx.coerceAtLeast(0)
    return Insets.of(horizontal, vertical, horizontal, vertical)
}
