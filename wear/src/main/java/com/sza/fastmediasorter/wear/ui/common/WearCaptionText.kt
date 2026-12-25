package com.sza.fastmediasorter.wear.ui.common

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material.LocalTextStyle
import androidx.wear.compose.material.Text

private const val CEILING_SP = 16f

/**
 * S3362: 12sp, not 11. Wear OS review item WO-V14 sets 12sp as the smallest size essential text may
 * take, and this floor is the size every list and cell caption in the module reaches on a long label
 * or at a large system font scale - which is exactly essential text. The game counters read the same
 * value, so they rise with it.
 */
private const val FLOOR_SP = 12f
private const val STEP_SP = 1f

/**
 * The owner requested double the first-pass width after bright type icons still overwhelmed the white
 * fill. The on-watch handoff checks that this wider stroke remains legible at [WearCaptionScale.Floor].
 */
private val OUTLINE_WIDTH = 2.dp

/**
 * The size rules every watch list row and cell caption obeys.
 *
 * S2129: the watch module had no auto-sizing at all - each screen took a different library style,
 * which is why captions read as ranging "from small to very small" while looking bigger on a
 * one-word label. The fix is one scale rather than a raised constant, so a screen inherits the
 * rule instead of restating a number.
 *
 * The ceiling and floor are fixed by the strategic spec (§3.3), not chosen here: below the floor
 * a caption on round glass is worse than truncated, so shrinking stops and ellipsis takes over.
 * S3362 raised the floor to the 12sp WO-V14 sets for essential text; the reason is at [FLOOR_SP].
 */
object WearCaptionScale {

    /** Starting size for every caption. */
    val Ceiling: TextUnit = CEILING_SP.sp

    /** Smallest size shrinking may reach; below this the caption truncates instead. */
    val Floor: TextUnit = FLOOR_SP.sp

    /**
     * The next size down from [current], or null once the floor is reached.
     *
     * Total and terminating by construction, which is the property the shrink loop rests on: a step
     * that could answer below the floor, or never answer null, would recompose forever. A [current]
     * already below the floor answers null rather than stepping further down.
     */
    fun nextSmaller(current: TextUnit): TextUnit? {
        val candidate = current.value - STEP_SP
        if (candidate < FLOOR_SP) {
            return null
        }
        return candidate.sp
    }
}

/** Characters a line may legitimately end after, so a break behind one is a word boundary and not a tear. */
private const val BREAK_AFTER_CHARS = "-/"

/**
 * Whether wrapping tore a word in two (S4468).
 *
 * Compose breaks a word that is wider than its line by characters, and it counts that against
 * `maxLines` like any other wrap: `tone_te` over `st` stays inside the line budget, so
 * [TextLayoutResult.hasVisualOverflow] stays false and the shrink loop never runs on it. A break is
 * a tear when neither neighbour of the boundary is whitespace and the character before it is not one
 * a line may end after. A line that ends on the whitespace that wrapped it, or behind a hyphen or
 * slash, is a clean break.
 *
 * Pure so the rule is checkable without a composition.
 *
 * @param lineEnds exclusive end offset of every line except the last; the last line carries no break.
 */
internal fun breaksMidWord(text: String, lineEnds: List<Int>): Boolean = lineEnds.any { end ->
    end in 1 until text.length &&
        !text[end - 1].isWhitespace() &&
        !text[end].isWhitespace() &&
        text[end - 1] !in BREAK_AFTER_CHARS
}

/**
 * Whether one layout report is the caption's last at the size and line budget it was laid out with (S5051).
 *
 * The shrink loop steps one size per recomposition, so every size between the ceiling and the settled
 * one is laid out and, unless held back, drawn - a first frame at the ceiling is where a word shows torn.
 * A report is final when the caption fits, or when it cannot step down and keeps its word whole: the
 * ellipsis it ends with at the floor is the settled look. A report that will still step down, or that
 * will collapse a torn word to one line, is not.
 *
 * Pure so the rule is checkable without a composition.
 *
 * @param needsStep the layout overflowed or tore a word.
 * @param canStepDown [WearCaptionScale.nextSmaller] has a smaller size to answer.
 * @param torn the layout broke a word across lines ([breaksMidWord]).
 */
internal fun captionSettled(needsStep: Boolean, canStepDown: Boolean, torn: Boolean): Boolean =
    !needsStep || (!canStepDown && !torn)

/**
 * A caption that starts at [WearCaptionScale.Ceiling] and steps down until it fits.
 *
 * Hand-rolled on purpose: `androidx.wear.compose:compose-material` is pinned at 1.2.1 on Compose
 * BOM 2024.02.00, where `Text` has no `autoSize` parameter. Do not swap this for a library call
 * that does not exist at this version.
 *
 * "Fits" means two things: no visual overflow, and no word torn across lines ([breaksMidWord]). A
 * word that is still torn at [WearCaptionScale.Floor] collapses the caption to one ellipsized line,
 * because the alternative on a narrow cell is a label read as three unrelated fragments.
 *
 * The chosen size is remembered per [text] and [maxLines] so it settles on one value instead of
 * oscillating between two. A width change alone - a column-count change, not something the watch
 * does while a list is on screen - therefore keeps the size already settled, which can be smaller
 * than the new width would allow but is never too large to fit.
 *
 * Inside a [WearCaptionGroup] (S4469) the size is the group's instead: every caption of the grid draws
 * at one value and any of them that overflows steps that value down. Only the size is shared - the
 * collapse to one ellipsized line stays with the caption whose word is torn.
 *
 * Colour and the remaining typography come from the ambient text style, so a caller inside a chip
 * slot keeps that slot's colour; only the size is owned here.
 *
 * Nothing is drawn until a layout report is final ([captionSettled]), so a cell laid out for the first
 * time never shows the ceiling-size frames the loop passes through (S5051). Layout and the report are
 * not held back - only the drawing - which is why the loop converges exactly as before.
 *
 * @param color overrides that inherited colour. The default [Color.Unspecified] is Compose's own
 * "keep whatever the ambient style says", so a caller that does not ask is unaffected. A caption
 * drawn over a picture has to state its colour, because the slot it inherits from knows nothing about
 * what is now behind it (S2177).
 * @param outlineColor turns on a second, lower drawing pass that strokes the same glyphs, so the
 * caption reads over an arbitrary picture without anything being drawn behind it (S2467). Both passes
 * take their size from the one [WearCaptionScale] state below, which is the whole reason this lives
 * here and not in the calling cell: two separate calls would each shrink on their own measurement and
 * the outline would slide off the fill on the first long file name.
 * @param keepTornLines keeps every line of a word still torn at the floor instead of collapsing to
 * one. A list row needs it: a file name has no spaces, and one ellipsized line of it reads the same
 * as its neighbours'.
 */
@Composable
fun WearCaptionText(
    text: String,
    modifier: Modifier = Modifier,
    maxLines: Int = 1,
    textAlign: TextAlign? = null,
    color: Color = Color.Unspecified,
    outlineColor: Color = Color.Unspecified,
    keepTornLines: Boolean = false
) {
    val group = LocalWearCaptionGroup.current
    var ownSize by remember(text, maxLines) { mutableStateOf(WearCaptionScale.Ceiling) }
    var collapsed by remember(text, maxLines) { mutableStateOf(false) }
    val size = group?.size ?: ownSize
    val lines = if (collapsed) 1 else maxLines
    val lowerSize: (TextUnit) -> Unit = { smaller ->
        if (group != null) {
            group.lowerTo(smaller)
        } else {
            ownSize = smaller
        }
    }
    var settled by remember(text, maxLines) { mutableStateOf(false) }
    val shrinkOnOverflow: (TextLayoutResult) -> Unit = { result ->
        val torn = breaksMidWord(text, (0 until result.lineCount - 1).map { line -> result.getLineEnd(line) })
        val needsStep = result.hasVisualOverflow || torn
        val smaller = if (needsStep) WearCaptionScale.nextSmaller(size) else null
        if (smaller != null) {
            lowerSize(smaller)
        } else if (needsStep && torn && !keepTornLines) {
            collapsed = true
        }
        settled = captionSettled(
            needsStep = needsStep,
            canStepDown = smaller != null,
            torn = torn && !keepTornLines
        )
    }
    // Read in the draw phase, so a report flipping it redraws the caption without recomposing it.
    val hideUntilSettled = Modifier.drawWithContent {
        if (settled) {
            drawContent()
        }
    }
    if (outlineColor == Color.Unspecified) {
        Text(
            text = text,
            color = color,
            fontSize = size,
            maxLines = lines,
            overflow = TextOverflow.Ellipsis,
            textAlign = textAlign,
            modifier = modifier.then(hideUntilSettled),
            onTextLayout = shrinkOnOverflow
        )
        return
    }
    val outlineStyle = LocalTextStyle.current.copy(
        drawStyle = Stroke(
            width = with(LocalDensity.current) { OUTLINE_WIDTH.toPx() },
            cap = StrokeCap.Round,
            join = StrokeJoin.Round
        )
    )
    // Neither pass fills the width. They used to, which silently overrode any caller that sizes the
    // caption to its text - a row centring an icon and its label as one pair got a full-width text
    // node back and drifted left again (2026-09-04). Same text, same `size`, so the two passes
    // measure identically and stay registered without being forced to a common width.
    Box(modifier = modifier.then(hideUntilSettled)) {
        // The stroke pass reports no layout on purpose. Both passes read the same `size`, so letting
        // each report an overflow would step the scale twice per frame and the caption would jump two
        // sizes down at once instead of one.
        Text(
            text = text,
            color = outlineColor,
            fontSize = size,
            maxLines = lines,
            overflow = TextOverflow.Ellipsis,
            textAlign = textAlign,
            style = outlineStyle
        )
        Text(
            text = text,
            color = color,
            fontSize = size,
            maxLines = lines,
            overflow = TextOverflow.Ellipsis,
            textAlign = textAlign,
            onTextLayout = shrinkOnOverflow
        )
    }
}
