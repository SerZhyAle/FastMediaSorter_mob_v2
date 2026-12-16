package com.sza.fastmediasorter.wear.ui.apps.tourist.spots

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.material.CompactChip
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.PositionIndicator
import androidx.wear.compose.material.Text
import com.sza.fastmediasorter.wear.R
import com.sza.fastmediasorter.wear.domain.tourist.WearSavedSpot
import com.sza.fastmediasorter.wear.ui.common.LocalWearDateTimeFormatter
import com.sza.fastmediasorter.wear.ui.common.LocalWearUnitSystem
import com.sza.fastmediasorter.wear.ui.common.StandardWearChip
import com.sza.fastmediasorter.wear.ui.common.WearListColumn
import com.sza.fastmediasorter.wear.ui.common.WearScreenScaffold
import com.sza.fastmediasorter.wear.ui.common.rememberWearListState
import com.sza.fastmediasorter.wear.ui.common.wearDestructiveChipColors
import com.sza.fastmediasorter.wear.ui.navigation.WearRoutes

private val ROW_SPACING = 2.dp
private val TITLE_BOTTOM_PADDING = 4.dp

/**
 * FMSAND-5665: the watch spot list, newest first. A tap makes the spot the arrow's target; the small chip
 * under it deletes. Renaming stays on the phone, because the watch asks for no typing.
 */
@Composable
fun TouristSpotsScreen(viewModel: TouristSpotsViewModel = hiltViewModel()) {
    val snapshot by viewModel.spots.collectAsStateWithLifecycle()
    val listState = rememberWearListState(positionKey = WearRoutes.TOURIST_SPOTS)
    WearScreenScaffold(
        contentPadding = PaddingValues(0.dp),
        scrollState = listState,
        positionIndicator = { PositionIndicator(listState) },
    ) {
        WearListColumn(modifier = Modifier.fillMaxSize(), state = listState) {
            item {
                Text(
                    text = stringResource(R.string.wear_tourist_action_spots),
                    style = MaterialTheme.typography.title3,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = TITLE_BOTTOM_PADDING),
                )
            }
            if (snapshot.live.isEmpty()) {
                item {
                    Text(
                        text = stringResource(R.string.wear_tourist_spot_empty),
                        style = MaterialTheme.typography.caption2,
                        color = MaterialTheme.colors.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            items(snapshot.live, key = { it.id }) { spot ->
                SpotRow(
                    spot = spot,
                    isActive = spot.id == snapshot.activeId,
                    onSelect = { viewModel.select(spot.id) },
                    onDelete = { viewModel.delete(spot.id) },
                )
            }
        }
    }
}

@Composable
private fun SpotRow(spot: WearSavedSpot, isActive: Boolean, onSelect: () -> Unit, onDelete: () -> Unit) {
    val time = LocalWearDateTimeFormatter.current.formatTime(spot.savedAtMillis, LocalWearUnitSystem.current)
    val secondary = if (isActive) "✓ ${stringResource(R.string.wear_tourist_spot_active)} · $time" else time
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(ROW_SPACING),
    ) {
        StandardWearChip(
            label = spot.label,
            secondaryLabel = secondary,
            onClick = onSelect,
            primary = isActive,
        )
        CompactChip(
            onClick = onDelete,
            label = {
                Text(
                    text = stringResource(R.string.wear_tourist_spot_delete),
                    style = MaterialTheme.typography.caption3,
                )
            },
            colors = wearDestructiveChipColors(),
        )
    }
}
