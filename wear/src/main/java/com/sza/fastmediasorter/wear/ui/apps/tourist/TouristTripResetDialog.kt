package com.sza.fastmediasorter.wear.ui.apps.tourist

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.material.Chip
import androidx.wear.compose.material.ChipColors
import androidx.wear.compose.material.ChipDefaults
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.PositionIndicator
import androidx.wear.compose.material.Text
import androidx.wear.compose.material.dialog.Dialog
import com.sza.fastmediasorter.wear.R
import com.sza.fastmediasorter.wear.domain.tourist.WearTouristHike
import com.sza.fastmediasorter.wear.ui.common.LocalWearDateTimeFormatter
import com.sza.fastmediasorter.wear.ui.common.LocalWearUnitSystem
import com.sza.fastmediasorter.wear.ui.common.WearDialogListColumn
import com.sza.fastmediasorter.wear.ui.common.rememberWearDialogListState
import com.sza.fastmediasorter.wear.ui.common.wearDestructiveChipColors

private val DIALOG_TITLE_GAP = 4.dp
private val HIKE_ROW_CORNER = 12.dp
private val HIKE_ROW_H_PADDING = 10.dp
private val HIKE_ROW_V_PADDING = 8.dp
private val HIKE_ROW_GAP = 2.dp

/**
 * FMSAND-5666: full-screen scrolling confirmation for resetting a non-empty watch trip. Three stacked
 * actions keep every label inside a small round glass (strategic section 7).
 */
@Composable
fun TouristTripResetDialog(
    onSaveAndReset: () -> Unit,
    onResetWithoutSaving: () -> Unit,
    onDismiss: () -> Unit,
) {
    Dialog(
        showDialog = true,
        onDismissRequest = onDismiss,
    ) {
        val listState = rememberWearDialogListState()
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colors.background),
        ) {
            WearDialogListColumn(
                modifier = Modifier.fillMaxSize(),
                state = listState,
            ) {
                item {
                    Text(
                        text = stringResource(R.string.wear_tourist_hike_reset_title),
                        style = MaterialTheme.typography.title3,
                        color = MaterialTheme.colors.onBackground,
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = DIALOG_TITLE_GAP),
                    )
                }
                item {
                    DialogChip(
                        label = stringResource(R.string.wear_tourist_hike_save_and_reset),
                        colors = ChipDefaults.primaryChipColors(),
                        onClick = onSaveAndReset,
                    )
                }
                item {
                    DialogChip(
                        label = stringResource(R.string.wear_tourist_hike_reset_only),
                        colors = wearDestructiveChipColors(),
                        onClick = onResetWithoutSaving,
                    )
                }
                item {
                    DialogChip(
                        label = stringResource(R.string.wear_tourist_hike_cancel),
                        colors = ChipDefaults.secondaryChipColors(),
                        onClick = onDismiss,
                    )
                }
            }
            PositionIndicator(listState)
        }
    }
}

/**
 * FMSAND-5666: bounded list of recent watch hikes, showing date, distance and duration in current units.
 */
@Composable
fun TouristRecentHikesDialog(
    hikes: List<WearTouristHike>,
    isMetric: Boolean,
    onDismiss: () -> Unit,
) {
    Dialog(
        showDialog = true,
        onDismissRequest = onDismiss,
    ) {
        val listState = rememberWearDialogListState()
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colors.background),
        ) {
            WearDialogListColumn(
                modifier = Modifier.fillMaxSize(),
                state = listState,
            ) {
                item {
                    Text(
                        text = stringResource(R.string.wear_tourist_hike_recent_title),
                        style = MaterialTheme.typography.title3,
                        color = MaterialTheme.colors.onBackground,
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = DIALOG_TITLE_GAP),
                    )
                }
                if (hikes.isEmpty()) {
                    item {
                        Text(
                            text = stringResource(R.string.wear_tourist_hike_recent_empty),
                            style = MaterialTheme.typography.body2,
                            color = MaterialTheme.colors.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                } else {
                    items(hikes, key = { it.id }) { hike ->
                        RecentHikeRow(hike = hike, isMetric = isMetric)
                    }
                }
                item {
                    DialogChip(
                        label = stringResource(R.string.wear_tourist_hike_cancel),
                        colors = ChipDefaults.secondaryChipColors(),
                        onClick = onDismiss,
                    )
                }
            }
            PositionIndicator(listState)
        }
    }
}

@Composable
private fun RecentHikeRow(
    hike: WearTouristHike,
    isMetric: Boolean,
) {
    val dateFormatter = LocalWearDateTimeFormatter.current
    val unitSystem = LocalWearUnitSystem.current
    val date = dateFormatter.formatDate(hike.endedAtMillis, unitSystem)
    val distance = formatDistanceText(hike.distanceMeters, isMetric)
    val duration = formatDuration((hike.endedAtMillis - hike.startedAtMillis).coerceAtLeast(0L))
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colors.surface, RoundedCornerShape(HIKE_ROW_CORNER))
            .padding(horizontal = HIKE_ROW_H_PADDING, vertical = HIKE_ROW_V_PADDING)
            .semantics(mergeDescendants = true) {},
        verticalArrangement = Arrangement.spacedBy(HIKE_ROW_GAP),
    ) {
        Text(
            text = date,
            style = MaterialTheme.typography.caption1,
            color = MaterialTheme.colors.onSurface,
        )
        Text(
            text = "$distance · $duration",
            style = MaterialTheme.typography.caption2,
            color = MaterialTheme.colors.onSurfaceVariant,
        )
    }
}

@Composable
private fun DialogChip(
    label: String,
    colors: ChipColors,
    onClick: () -> Unit,
) {
    Chip(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        label = {
            Text(
                text = label,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        colors = colors,
    )
}
