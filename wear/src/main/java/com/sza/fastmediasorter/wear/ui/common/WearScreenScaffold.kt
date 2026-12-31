package com.sza.fastmediasorter.wear.ui.common

import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.ScalingLazyListState
import androidx.wear.compose.material.TimeTextDefaults
import com.sza.ui.wear.WearScreenScaffold as KitWearScreenScaffold
import com.sza.ui.wear.wearBandEdgeOffset as kitWearBandEdgeOffset
import com.sza.ui.wear.wearBelowSquareBand as kitWearBelowSquareBand
import com.sza.ui.wear.wearCenteredSquareSide as kitWearCenteredSquareSide
import com.sza.ui.wear.wearChordInset as kitWearChordInset
import com.sza.ui.wear.wearIsCompactScreen as kitWearIsCompactScreen
import com.sza.ui.wear.wearMaxSquareSide as kitWearMaxSquareSide
import com.sza.ui.wear.wearRingInset as kitWearRingInset
import com.sza.ui.wear.wearScreenInsets as kitWearScreenInsets
import com.sza.ui.wear.wearScrollViewportInset as kitWearScrollViewportInset
import com.sza.ui.wear.wearSideBandInset as kitWearSideBandInset
import com.sza.ui.wear.wearStackedSquareSide as kitWearStackedSquareSide

private val TIME_TEXT_PADDING_DP = 2.dp
private const val CLOCK_SAMPLE_TEXT = "00:00"
private val BATTERY_BAR_HEIGHT_DP = 2.5.dp
private val BATTERY_BAR_GAP_DP = 1.dp
private val CLOCK_SCROLL_SLOP = 2.dp
private val CLOCK_CLEARANCE_DP = 28.dp

/** Paired scroll states owned by a screen with a list and a scrollable state block. */
typealias WearScreenScrolls = com.sza.ui.wear.WearScreenScrolls

/** Placement of a band beneath the centered square panel. */
typealias WearBandPlacement = com.sza.ui.wear.WearBandPlacement

/**
 * Common root for every watch screen, delegating layout, clock and battery bar to
 * `com.sza.ui:wear-kit-core` while supplying the host [WearAppBackground] slot.
 */
@Composable
@Suppress("LongParameterList")
fun WearScreenScaffold(
    modifier: Modifier = Modifier,
    positionIndicator: (@Composable () -> Unit)? = null,
    pageIndicator: (@Composable () -> Unit)? = null,
    scrollState: ScalingLazyListState? = null,
    showTimeText: Boolean = true,
    contentPadding: PaddingValues = wearScreenInsets(),
    background: Color = Color.Transparent,
    content: @Composable BoxScope.() -> Unit
) {
    val wallpaperState = LocalWearWallpaperState.current
    KitWearScreenScaffold(
        modifier = modifier,
        positionIndicator = positionIndicator,
        pageIndicator = pageIndicator,
        scrollState = scrollState,
        showTimeText = showTimeText,
        contentPadding = contentPadding,
        background = background,
        backgroundContent = if (wallpaperState.showsWallpaper) {
            {
                WearAppBackground(
                    background = wallpaperState.background,
                    running = wallpaperState.isResumed
                )
            }
        } else {
            null
        },
        content = content
    )
}

@Composable
fun wearScreenInsets(): PaddingValues = kitWearScreenInsets()

@Composable
fun wearMaxSquareSide(): Dp = kitWearMaxSquareSide()

@Composable
fun wearRingInset(): Dp = kitWearRingInset()

@Composable
fun wearSideBandInset(controlHeight: Dp): Dp = kitWearSideBandInset(controlHeight = controlHeight)

@Composable
fun wearChordInset(edgeOffset: Dp, clearInOriginal: Boolean = false): Dp =
    kitWearChordInset(edgeOffset = edgeOffset, clearInOriginal = clearInOriginal)

@Composable
fun wearBandEdgeOffset(bandWidth: Dp, clearInOriginal: Boolean = false): Dp =
    kitWearBandEdgeOffset(bandWidth = bandWidth, clearInOriginal = clearInOriginal)

@Composable
fun wearScrollViewportInset(): Dp = kitWearScrollViewportInset()

@Composable
fun wearCenteredSquareSide(): Dp = kitWearCenteredSquareSide()

@Composable
fun wearBelowSquareBand(bandHeight: Dp): WearBandPlacement = kitWearBelowSquareBand(bandHeight = bandHeight)

@Composable
fun wearStackedSquareSide(extraHeight: Dp): Dp = kitWearStackedSquareSide(extraHeight = extraHeight)

@Composable
fun wearIsCompactScreen(): Boolean = kitWearIsCompactScreen()

/**
 * Top padding for scrolling lists whose first item starts below `TimeText` and the battery bar,
 * ensuring resting content never overlaps the clock on any round screen size or font scale.
 */
@Composable
fun wearClockClearance(): Dp = wearClockClearanceDp(
    clockTextHeight = rememberClockTextHeight(TimeTextDefaults.timeTextStyle()),
    uniformRoundInset = wearScreenInsets().calculateTopPadding(),
)

@Composable
private fun rememberClockTextHeight(textStyle: TextStyle): Dp = with(LocalDensity.current) {
    rememberTextMeasurer().measure(CLOCK_SAMPLE_TEXT, textStyle).size.height.toDp()
}

/** Vertical space from the top edge through `TimeText`, the battery bar, and [CLOCK_SCROLL_SLOP]. */
internal fun clockClearanceBottom(clockTextHeight: Dp): Dp =
    TIME_TEXT_PADDING_DP + clockTextHeight + BATTERY_BAR_GAP_DP + BATTERY_BAR_HEIGHT_DP + CLOCK_SCROLL_SLOP

/** Pure top-clearance calculation shared by [wearClockClearance] and unit tests. */
internal fun wearClockClearanceDp(clockTextHeight: Dp, uniformRoundInset: Dp): Dp =
    maxOf(CLOCK_CLEARANCE_DP, uniformRoundInset, clockClearanceBottom(clockTextHeight))
