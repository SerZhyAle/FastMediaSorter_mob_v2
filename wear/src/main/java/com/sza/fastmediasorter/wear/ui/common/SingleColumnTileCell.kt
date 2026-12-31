package com.sza.fastmediasorter.wear.ui.common

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.IntrinsicMeasurable
import androidx.compose.ui.layout.IntrinsicMeasureScope
import androidx.compose.ui.layout.LayoutModifier
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material.LocalContentColor
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Text
import com.sza.fastmediasorter.wear.domain.model.WearThumbnail
import com.sza.fastmediasorter.wear.ui.theme.WearAppTheme
import com.sza.fastmediasorter.wear.util.GridColumnFit

/** The icon keeps the grid cell's square, so a thumbnail crops identically in both view modes. */
private const val SQUARE_RATIO = 1f

private val SINGLE_COLUMN_ROW_MIN_HEIGHT: Dp = GridColumnFit.DEFAULT_MIN_TARGET_DP.dp
private val SINGLE_COLUMN_TEXT_START_PADDING: Dp = 8.dp
private val SINGLE_COLUMN_ROW_PADDING_HORIZONTAL: Dp = 4.dp
private val SINGLE_COLUMN_ROW_PADDING_VERTICAL: Dp = 2.dp
private val SELECTION_BORDER_WIDTH: Dp = 2.dp

/** Opacity of the secondary line: subordinate to the caption, still white so it clears the wallpaper. */
private const val SECONDARY_TEXT_ALPHA = 0.7f

/** S5146: opacity of the glyph and caption of a disabled cell. */
private const val DISABLED_ALPHA = 0.5f

/** A one-column row has height to spare and no width: one line leaves neighbouring names alike. */
private const val SINGLE_COLUMN_CAPTION_LINES = 2

/**
 * Keeps the picture out of the row's intrinsic pass. A decoded thumbnail reports its bitmap size
 * there, which made the row as tall as the bitmap and left the caption a few letters of width.
 * The stated width is the smallest tile, so the caption's height is estimated against real room.
 */
private val rowSizedPicture = object : LayoutModifier {
    override fun MeasureScope.measure(measurable: Measurable, constraints: Constraints): MeasureResult {
        val placeable = measurable.measure(constraints)
        return layout(placeable.width, placeable.height) { placeable.place(0, 0) }
    }

    override fun IntrinsicMeasureScope.minIntrinsicWidth(measurable: IntrinsicMeasurable, height: Int): Int =
        SINGLE_COLUMN_ROW_MIN_HEIGHT.roundToPx()

    override fun IntrinsicMeasureScope.maxIntrinsicWidth(measurable: IntrinsicMeasurable, height: Int): Int =
        SINGLE_COLUMN_ROW_MIN_HEIGHT.roundToPx()

    override fun IntrinsicMeasureScope.minIntrinsicHeight(measurable: IntrinsicMeasurable, width: Int): Int = 0

    override fun IntrinsicMeasureScope.maxIntrinsicHeight(measurable: IntrinsicMeasurable, width: Int): Int = 0
}

/**
 * S2526: A single-column item cell that retains the rich square icon/thumbnail tile layout from grid mode.
 *
 * Instead of degrading into uniform Chip buttons in single-column / list mode, this composable renders
 * the square icon/thumbnail tile beside its caption (with [WearCellShape] and matching
 * placeholder/thumbnail scaling), plus an optional secondary line under the caption.
 *
 * DELIBERATE, DO NOT "RESTORE" - four decisions here look like omissions and are not (owner rulings
 * 2026-09-04 and 2026-09-08, judged on the watch, screenshots under `temp/scratch/`):
 *
 * - **No plate behind the icon either, and the icon spans the row's height** (S2759, owner ruling
 *   2026-09-08). The tile was a fixed 52 dp square filled with `surface` - the last opaque rectangle
 *   left in the row once the chip plate went - and against the three-column grid, where the glyph
 *   lies straight on the wallpaper and fills its cell, the list read as icons boxed in. The row now
 *   measures at its own intrinsic height and the icon fills it, so both view modes draw one glyph the
 *   same way. Re-introducing a fill or a fixed tile size undoes that comparison.
 *
 * - **No chip plate.** The row paints NO background and takes no `ChipColors`. It carried
 *   `ChipDefaults.primaryChipColors()`, and the owner called the resulting blue-grey slab ugly. What
 *   stands behind a row now is the app wallpaper. Re-adding a background is a product change, not a
 *   cleanup; the six call sites that used to pass `colors` were emptied in the same change, so a
 *   re-added parameter would arrive unused.
 * - **White caption with a black outline**, stated here rather than inherited. With the plate gone
 *   there is no known colour behind the text - the wallpaper moves and can be any picture - so the
 *   outline pass is the only thing keeping it legible without drawing a box back in. An earlier
 *   revision took the colour from the chip's own `contentColor`, which was the correct fix WHILE a
 *   plate existed and is wrong without one: `onPrimary` is near-black and vanishes on the wallpaper.
 * - **The pair is centred, so the icon column is ragged.** `horizontalArrangement = Arrangement.Center`
 *   plus a non-filling weight put the tile and its label in the middle of the row together. Icons
 *   therefore start at a different x on every row, by design: a left-pinned pair left the right half
 *   of a round display empty, which the owner read as a broken layout. Aligning the icons again
 *   brings that back.
 *
 * @param thumbnail image bitmap or placeholder state.
 * @param caption main text label for the item.
 * @param onClick primary click action.
 * @param modifier external layout modifier.
 * @param onLongClick optional long-press gesture handler.
 * @param captionLayout layout rules for caption lines.
 * @param secondaryText optional detail line (e.g. file size, duration, server address).
 * @param selected whether the cell is highlighted with a selection border.
 * @param enabled false draws an inert cell that takes neither gesture. Its glyph and caption are
 * dimmed while the secondary line is not, because that line is where the caller says why.
 * @param fallback composable slot for rendering fallback icons.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
// A cell is a layout with slots, not a data carrier: the count is thumbnail + caption + the two
// click roles + five presentation options + one composable slot, each already documented above.
// Bundling them into a parameter object would hide which ones a call site actually sets.
@Suppress("LongParameterList")
fun SingleColumnTileCell(
    thumbnail: WearThumbnail,
    caption: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    onLongClick: (() -> Unit)? = null,
    captionLayout: CellCaption = CellCaption(),
    secondaryText: String? = null,
    selected: Boolean = false,
    enabled: Boolean = true,
    fallback: @Composable (Modifier) -> Unit
) {
    val containerShape = WearCellShape
    val borderModifier = if (selected) {
        Modifier.border(SELECTION_BORDER_WIDTH, MaterialTheme.colors.primary, containerShape)
    } else {
        Modifier
    }
    val dimModifier = if (enabled) Modifier else Modifier.alpha(DISABLED_ALPHA)
    // A disabled row is announced together with its reason, or TalkBack reports only that it is off.
    val description = if (enabled) caption else listOfNotNull(caption, secondaryText).joinToString()

    Row(
        modifier = modifier
            .fillMaxWidth()
            // The row states its own height so the icon has one to fill; the minimum is applied
            // INSIDE it, because an intrinsic pass placed outside a minimum reports the caption's
            // bare height and would shrink the touch target below the watch minimum.
            .height(IntrinsicSize.Min)
            .defaultMinSize(minHeight = SINGLE_COLUMN_ROW_MIN_HEIGHT)
            .clip(containerShape)
            .then(borderModifier)
            .combinedClickable(
                enabled = enabled,
                onClick = onClick,
                onLongClick = onLongClick,
                role = Role.Button
            )
            .semantics { contentDescription = description }
            .padding(
                horizontal = SINGLE_COLUMN_ROW_PADDING_HORIZONTAL,
                vertical = SINGLE_COLUMN_ROW_PADDING_VERTICAL
            ),
        verticalAlignment = Alignment.CenterVertically,
        // The tile and its caption are centred as ONE pair rather than pinned to the left edge. A
        // full-width row whose content starts at the left leaves the right half of a round watch
        // empty, which reads as a broken layout rather than as spare room (owner ruling 2026-09-04).
        // The cost is a ragged icon column down the list, accepted deliberately: the alternative was
        // enlarging the caption, which sizes each row differently because the caption auto-shrinks.
        horizontalArrangement = Arrangement.Center
    ) {
        Box(
            modifier = rowSizedPicture
                // No plate, and the height is the row's own: the glyph sits on the wallpaper and
                // spans the line it belongs to, which is exactly what the three-column cell does
                // (S2759). A square is kept so a thumbnail crops the same way in both view modes.
                .fillMaxHeight()
                .aspectRatio(SQUARE_RATIO)
                .clip(containerShape)
                .then(dimModifier),
            contentAlignment = Alignment.Center
        ) {
            CellPicture(thumbnail = thumbnail, fallback = fallback)
        }

        // No plate stands behind the text any more, so the caption states its own colours: glyphs
        // stroked in the opposite tone (S2467's outline pass). What is behind a row is now the
        // wallpaper - a moving, arbitrary picture - and an outline is the only treatment that
        // survives it without drawing a box back in.
        // S2522: which tone is the glyph and which the stroke follows the scheme, because the
        // wallpaper's own fill does. A light scheme paints that fill white, and a white glyph on it
        // disappears - the outlined caption would survive, but the secondary line below has no
        // outline to survive on.
        val glyphColor = if (WearAppTheme.colors.isLight) Color.Black else Color.White
        val glyphOutlineColor = if (WearAppTheme.colors.isLight) Color.White else Color.Black
        CompositionLocalProvider(LocalContentColor provides glyphColor) {
            Column(
                modifier = Modifier
                    // `fill = false` is what makes the centring visible: a filled weight would take
                    // the whole remaining width and re-create the empty right side the pair is being
                    // moved away from. The weight is still declared so a long caption is capped by
                    // the row instead of pushing the tile off the glass.
                    .weight(1f, fill = false)
                    .padding(start = SINGLE_COLUMN_TEXT_START_PADDING, end = SINGLE_COLUMN_ROW_PADDING_HORIZONTAL),
                verticalArrangement = Arrangement.Center
            ) {
                WearCaptionText(
                    text = caption,
                    modifier = dimModifier,
                    maxLines = captionLayout.maxLines.coerceAtLeast(SINGLE_COLUMN_CAPTION_LINES),
                    textAlign = TextAlign.Start,
                    color = glyphColor,
                    outlineColor = glyphOutlineColor,
                    keepTornLines = true
                )
                if (!secondaryText.isNullOrEmpty()) {
                    Text(
                        text = secondaryText,
                        style = MaterialTheme.typography.caption2,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        color = glyphColor.copy(alpha = SECONDARY_TEXT_ALPHA)
                    )
                }
            }
        }
    }
}
