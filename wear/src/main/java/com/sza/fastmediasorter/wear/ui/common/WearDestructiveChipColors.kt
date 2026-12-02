package com.sza.fastmediasorter.wear.ui.common

import androidx.compose.runtime.Composable
import androidx.wear.compose.material.ChipColors
import androidx.wear.compose.material.ChipDefaults
import androidx.wear.compose.material.MaterialTheme

/**
 * The red filled role of a chip whose tap deletes or zeroes data, the watch counterpart of the phone's
 * destructive button.
 *
 * One function so the deletion dialog's confirming chip, a destructive menu entry and a compact chip
 * on a dashboard cannot drift apart: a second hand-written error/onError pair is how the same danger
 * ended up grey in two surfaces and red in the third.
 */
@Composable
fun wearDestructiveChipColors(): ChipColors = ChipDefaults.chipColors(
    backgroundColor = MaterialTheme.colors.error,
    contentColor = MaterialTheme.colors.onError
)
