package com.sza.fastmediasorter.wear.ui.common

import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.sza.ui.wear.StandardWearChip as KitStandardWearChip
import com.sza.ui.wear.StandardWearLongPressChip as KitStandardWearLongPressChip

@Composable
fun StandardWearChip(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    secondaryLabel: String? = null,
    icon: (@Composable BoxScope.() -> Unit)? = null,
    primary: Boolean = true,
    enabled: Boolean = true
) {
    KitStandardWearChip(
        label = label,
        onClick = onClick,
        modifier = modifier,
        secondaryLabel = secondaryLabel,
        icon = icon,
        primary = primary,
        enabled = enabled
    )
}

@Composable
fun StandardWearLongPressChip(
    label: String,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier,
    secondaryLabel: String? = null,
    icon: (@Composable BoxScope.() -> Unit)? = null,
    primary: Boolean = true
) {
    KitStandardWearLongPressChip(
        label = label,
        onClick = onClick,
        onLongClick = onLongClick,
        modifier = modifier,
        secondaryLabel = secondaryLabel,
        icon = icon,
        primary = primary
    )
}
