package com.sza.fastmediasorter.wear.ui.common

import androidx.compose.foundation.layout.RowScope
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.Dp

@Composable
internal fun CenteredGridRow(
    columns: Int,
    itemCount: Int,
    gap: Dp,
    content: @Composable RowScope.() -> Unit
) {
    com.sza.ui.wear.CenteredGridRow(
        columns = columns,
        itemCount = itemCount,
        gap = gap,
        content = content
    )
}
