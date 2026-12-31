package com.sza.fastmediasorter.wear.ui.common

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.sza.ui.wear.StandardWearToggleChip as KitStandardWearToggleChip

@Composable
fun StandardWearToggleChip(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    radio: Boolean = false,
    accessibilityLabel: String = label,
    narrow: Boolean = false
) {
    KitStandardWearToggleChip(
        label = label,
        checked = checked,
        onCheckedChange = onCheckedChange,
        modifier = modifier,
        radio = radio,
        accessibilityLabel = accessibilityLabel,
        narrow = narrow
    )
}
