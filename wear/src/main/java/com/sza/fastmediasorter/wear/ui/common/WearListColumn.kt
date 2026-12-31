package com.sza.fastmediasorter.wear.ui.common

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.ScalingLazyListScope
import androidx.wear.compose.foundation.lazy.ScalingLazyListState
import androidx.wear.compose.foundation.lazy.ScalingParams
import com.sza.fastmediasorter.wear.util.GridColumnFit
import com.sza.ui.wear.WearDialogListColumn as KitWearDialogListColumn
import com.sza.ui.wear.WearListColumn as KitWearListColumn
import com.sza.ui.wear.WearListSnapToTop as KitWearListSnapToTop
import com.sza.ui.wear.rememberWearDialogListState as kitRememberWearDialogListState
import com.sza.ui.wear.rememberWearListState as kitRememberWearListState
import com.sza.ui.wear.wearBoundedViewportInset as kitWearBoundedViewportInset
import com.sza.ui.wear.wearDialogListContentPadding as kitWearDialogListContentPadding
import com.sza.ui.wear.wearListContentPadding as kitWearListContentPadding
import com.sza.ui.wear.wearListHorizontalInset as kitWearListHorizontalInset
import com.sza.ui.wear.wearListRowWidth as kitWearListRowWidth

const val WEAR_LIST_ANCHOR = com.sza.ui.wear.WEAR_LIST_ANCHOR

const val WEAR_LIST_UNTITLED_ANCHOR = com.sza.ui.wear.WEAR_LIST_UNTITLED_ANCHOR

const val WEAR_LIST_NO_ANCHOR = com.sza.ui.wear.WEAR_LIST_NO_ANCHOR

@Composable
fun rememberWearListState(
    initialCenterItemIndex: Int = WEAR_LIST_ANCHOR,
    positionKey: String? = null,
    restored: Boolean = false
): ScalingLazyListState = kitRememberWearListState(
    initialCenterItemIndex = initialCenterItemIndex,
    positionKey = positionKey,
    restored = restored
)

@Composable
fun WearListSnapToTop(state: ScalingLazyListState, active: Boolean) =
    KitWearListSnapToTop(state = state, active = active)

/** Pure horizontal inset helper retained for unit test coverage (S4986). */
internal fun wearListHorizontalInset(screenHorizontalInset: Dp, edgeClearance: Dp): Dp =
    maxOf(screenHorizontalInset, edgeClearance)

@Composable
fun wearListHorizontalInset(): Dp =
    kitWearListHorizontalInset(edgeClearance = wearEdgeAffordanceClearance())

@Composable
fun wearListContentPadding(
    top: Dp = wearScreenInsets().calculateTopPadding(),
    bottom: Dp = wearScreenInsets().calculateBottomPadding() + GridColumnFit.DEFAULT_MIN_TARGET_DP.dp
): PaddingValues = kitWearListContentPadding(
    top = top,
    bottom = bottom,
    edgeClearance = wearEdgeAffordanceClearance()
)

@Composable
fun wearListRowWidth(available: Dp): Dp =
    kitWearListRowWidth(available = available, edgeClearance = wearEdgeAffordanceClearance())

@Composable
fun wearDialogListContentPadding(): PaddingValues = kitWearDialogListContentPadding()

@Composable
fun wearBoundedViewportInset(): Dp = kitWearBoundedViewportInset()

@Composable
fun rememberWearDialogListState(): ScalingLazyListState = kitRememberWearDialogListState()

@Composable
fun WearDialogListColumn(
    state: ScalingLazyListState,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = wearDialogListContentPadding(),
    verticalArrangement: Arrangement.Vertical = Arrangement.spacedBy(4.dp),
    content: ScalingLazyListScope.() -> Unit
) {
    KitWearDialogListColumn(
        state = state,
        modifier = modifier,
        contentPadding = contentPadding,
        verticalArrangement = verticalArrangement,
        content = content
    )
}

@Suppress("LongParameterList")
@Composable
fun WearListColumn(
    state: ScalingLazyListState,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = wearListContentPadding(),
    scalingParams: ScalingParams = WearGridScalingParams,
    verticalArrangement: Arrangement.Vertical = Arrangement.spacedBy(4.dp),
    centered: Boolean = false,
    rotary: Boolean = true,
    content: ScalingLazyListScope.() -> Unit
) {
    KitWearListColumn(
        state = state,
        modifier = modifier,
        contentPadding = contentPadding,
        scalingParams = scalingParams,
        verticalArrangement = verticalArrangement,
        centered = centered,
        rotary = rotary,
        content = content
    )
}
