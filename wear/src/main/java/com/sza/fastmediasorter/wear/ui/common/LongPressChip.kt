package com.sza.fastmediasorter.wear.ui.common

import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.RowScope
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.wear.compose.material.ChipColors
import androidx.wear.compose.material.ChipDefaults
import com.sza.ui.wear.LongPressChip as KitLongPressChip

@Composable
fun LongPressChip(
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    label: @Composable RowScope.() -> Unit,
    modifier: Modifier = Modifier,
    icon: (@Composable BoxScope.() -> Unit)? = null,
    secondaryLabel: (@Composable RowScope.() -> Unit)? = null,
    colors: ChipColors = ChipDefaults.primaryChipColors()
) {
    KitLongPressChip(
        onClick = onClick,
        onLongClick = onLongClick,
        label = label,
        modifier = modifier,
        icon = icon,
        secondaryLabel = secondaryLabel,
        colors = colors
    )
}
