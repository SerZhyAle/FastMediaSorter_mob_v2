package com.sza.fastmediasorter.wear.ui.common

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import com.sza.ui.wear.StandardWearCard as KitStandardWearCard

internal val WearCardCorner: Dp = com.sza.ui.wear.WearCardCorner

internal val WearHeroCorner: Dp = com.sza.ui.wear.WearHeroCorner

internal val WearCardShape: Shape = com.sza.ui.wear.WearCardShape

internal val WearHeroShape: Shape = com.sza.ui.wear.WearHeroShape

@Composable
fun StandardWearCard(
    onClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    title: (@Composable () -> Unit)? = null,
    timeOrBadge: (@Composable () -> Unit)? = null,
    cornerShape: Shape = WearCardShape,
    content: @Composable ColumnScope.() -> Unit
) {
    KitStandardWearCard(
        onClick = onClick,
        modifier = modifier,
        title = title,
        timeOrBadge = timeOrBadge,
        cornerShape = cornerShape,
        content = content
    )
}
