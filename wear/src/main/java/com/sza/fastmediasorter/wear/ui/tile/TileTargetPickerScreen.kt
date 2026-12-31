package com.sza.fastmediasorter.wear.ui.tile

import android.app.RemoteInput
import android.graphics.Bitmap
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavController
import androidx.wear.compose.foundation.lazy.ScalingLazyListState
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.material.Chip
import androidx.wear.compose.material.ChipDefaults
import androidx.wear.compose.material.CircularProgressIndicator
import androidx.wear.compose.material.Icon
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.PositionIndicator
import androidx.wear.compose.material.Text
import com.sza.fastmediasorter.wear.R
import com.sza.fastmediasorter.wear.domain.model.NetworkSource
import com.sza.fastmediasorter.wear.domain.model.WearStreamChannel
import com.sza.fastmediasorter.wear.domain.model.WearTileKind
import com.sza.fastmediasorter.wear.tile.formatWearStreamTileSubtitle
import com.sza.fastmediasorter.wear.tile.isVideoLikeMediaKind
import com.sza.fastmediasorter.wear.ui.common.WEAR_LIST_NO_ANCHOR
import com.sza.fastmediasorter.wear.ui.common.WEAR_SEARCH_INPUT_KEY
import com.sza.fastmediasorter.wear.ui.common.WearListColumn
import com.sza.fastmediasorter.wear.ui.common.WearListSnapToTop
import com.sza.fastmediasorter.wear.ui.common.WearScreenScaffold
import com.sza.fastmediasorter.wear.ui.common.launchWearSearchInput
import com.sza.fastmediasorter.wear.ui.common.rememberWearListState
import com.sza.fastmediasorter.wear.ui.common.wearClockClearance
import com.sza.fastmediasorter.wear.ui.common.wearListContentPadding
import com.sza.fastmediasorter.wear.ui.streams.helpers.WearStreamRubricCatalog
import kotlinx.coroutines.flow.collectLatest

private const val MAX_LABEL_LINES = 2
private const val MAX_SUBTITLE_LINES = 1
private val HEADER_VERTICAL_PADDING = 8.dp
private val LOADING_PADDING = 16.dp
private val EMPTY_VERTICAL_PADDING = 8.dp

private data class PickerActions(
    val onSearch: () -> Unit,
    val onClearSearch: () -> Unit,
    val onSelectResource: (NetworkSource) -> Unit,
    val onSelectStream: (WearStreamChannel) -> Unit,
    val loadArtwork: suspend (WearStreamChannel) -> Bitmap?
)

/**
 * S1955: Screen for selecting which target (resource or stream) a tile represents.
 */
@Composable
fun TileTargetPickerScreen(
    navController: NavController,
    viewModel: TileTargetPickerViewModel = hiltViewModel()
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    // Keep the title and search chip visible on the opening frame instead of anchor-scrolling past them.
    val listState = rememberWearListState(initialCenterItemIndex = WEAR_LIST_NO_ANCHOR)
    WearListSnapToTop(state = listState, active = !uiState.isLoading)
    val context = LocalContext.current
    val searchHint = stringResource(R.string.wear_streams_search_hint)
    val searchUnavailable = stringResource(R.string.wear_streams_search_unavailable)

    val searchLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val input = result.data
            ?.let { RemoteInput.getResultsFromIntent(it) }
            ?.getCharSequence(WEAR_SEARCH_INPUT_KEY)
            ?.toString()
        if (input != null) {
            viewModel.setQuery(input)
        }
    }

    LaunchedEffect(Unit) {
        viewModel.doneEvent.collectLatest {
            navController.popBackStack()
        }
    }

    val actions = PickerActions(
        onSearch = {
            launchWearSearchInput(
                searchHint = searchHint,
                onUnavailable = {
                    Toast.makeText(context, searchUnavailable, Toast.LENGTH_SHORT).show()
                },
                launch = searchLauncher::launch
            )
        },
        onClearSearch = viewModel::clearQuery,
        onSelectResource = viewModel::selectResource,
        onSelectStream = viewModel::selectStream,
        loadArtwork = viewModel::getChannelArtwork
    )

    WearScreenScaffold(
        contentPadding = PaddingValues(0.dp),
        scrollState = listState,
        positionIndicator = { PositionIndicator(listState) }
    ) {
        PickerListContent(
            uiState = uiState,
            listState = listState,
            actions = actions
        )
    }
}

@Composable
private fun PickerListContent(
    uiState: TileTargetPickerUiState,
    listState: ScalingLazyListState,
    actions: PickerActions
) {
    WearListColumn(
        modifier = Modifier.fillMaxSize(),
        state = listState,
        contentPadding = wearListContentPadding(top = wearClockClearance())
    ) {
        item {
            PickerHeader(kind = uiState.kind)
        }

        if (uiState.hasAnyChannels) {
            item {
                PickerSearchChip(
                    query = uiState.query,
                    onSearch = actions.onSearch,
                    onClearSearch = actions.onClearSearch
                )
            }
        }

        if (uiState.isLoading) {
            item {
                CircularProgressIndicator(modifier = Modifier.padding(LOADING_PADDING))
            }
        } else if (uiState.rows.isEmpty()) {
            item {
                PickerEmptyContent(
                    kind = uiState.kind,
                    filtered = uiState.query.isNotBlank()
                )
            }
        } else {
            items(uiState.rows) { row ->
                when (row) {
                    is PickerRow.ResourceRow -> {
                        PickerResourceChip(
                            source = row.source,
                            onClick = { actions.onSelectResource(row.source) }
                        )
                    }
                    is PickerRow.StreamRow -> {
                        PickerStreamChip(
                            channel = row.channel,
                            loadArtwork = actions.loadArtwork,
                            onClick = { actions.onSelectStream(row.channel) }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PickerSearchChip(
    query: String,
    onSearch: () -> Unit,
    onClearSearch: () -> Unit
) {
    val hasQuery = query.isNotBlank()
    Chip(
        onClick = if (hasQuery) onClearSearch else onSearch,
        icon = {
            Icon(
                imageVector = if (hasQuery) Icons.Default.Close else Icons.Filled.Search,
                contentDescription = null
            )
        },
        label = {
            Text(
                text = if (hasQuery) {
                    stringResource(R.string.wear_refine_menu_clear_search, query)
                } else {
                    stringResource(R.string.wear_streams_search)
                },
                maxLines = MAX_LABEL_LINES
            )
        },
        colors = ChipDefaults.secondaryChipColors(),
        modifier = Modifier.fillMaxWidth()
    )
}

@Composable
private fun PickerResourceChip(
    source: NetworkSource,
    onClick: () -> Unit
) {
    Chip(
        onClick = onClick,
        label = {
            Text(
                text = source.name,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )
        },
        secondaryLabel = {
            Text(
                text = source.server,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )
        },
        modifier = Modifier.fillMaxWidth(),
        colors = ChipDefaults.primaryChipColors()
    )
}

/** Shows station artwork, name with a play cue, and genre/country subtitle - never the raw URL. */
@Composable
private fun PickerStreamChip(
    channel: WearStreamChannel,
    loadArtwork: suspend (WearStreamChannel) -> Bitmap?,
    onClick: () -> Unit
) {
    val context = LocalContext.current
    val artworkBitmap by produceState<Bitmap?>(initialValue = null, channel.url, channel.faviconIndex) {
        value = loadArtwork(channel)
    }
    val kindRes = if (isVideoLikeMediaKind(channel.mediaKind)) {
        R.string.wear_streams_filter_kind_video
    } else {
        R.string.wear_streams_filter_kind_audio
    }
    val subtitle = formatWearStreamTileSubtitle(
        genre = WearStreamRubricCatalog.label(context, channel.topic) ?: channel.category,
        country = channel.country,
        fallback = stringResource(kindRes)
    )
    Chip(
        onClick = onClick,
        icon = {
            val bitmap = artworkBitmap
            val iconModifier = Modifier.size(ChipDefaults.LargeIconSize)
            if (bitmap != null) {
                Image(bitmap = bitmap.asImageBitmap(), contentDescription = null, modifier = iconModifier)
            } else {
                Icon(
                    painter = painterResource(R.drawable.ic_stream),
                    contentDescription = null,
                    modifier = iconModifier
                )
            }
        },
        label = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = channel.name,
                    maxLines = MAX_LABEL_LINES,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Icon(
                    imageVector = Icons.Default.PlayArrow,
                    contentDescription = null,
                    modifier = Modifier.size(ChipDefaults.SmallIconSize)
                )
            }
        },
        secondaryLabel = subtitle?.let { text ->
            {
                Text(text = text, maxLines = MAX_SUBTITLE_LINES, overflow = TextOverflow.Ellipsis)
            }
        },
        modifier = Modifier.fillMaxWidth(),
        colors = ChipDefaults.primaryChipColors()
    )
}

@Composable
private fun PickerHeader(kind: WearTileKind) {
    val titleRes = when (kind) {
        WearTileKind.RESOURCE -> R.string.wear_tile_picker_title_resource
        WearTileKind.STREAM -> R.string.wear_tile_picker_title_stream
        // A kind with no assignable target leaves the picker before it draws (S2511); these branches exist
        // to keep the classification total, not because the screen can show them.
        WearTileKind.FAVOURITES -> R.string.wear_tile_favourites_label
        WearTileKind.PROGRAMS -> R.string.wear_tile_programs_label
        WearTileKind.SECTIONS -> R.string.wear_tile_sections_label
    }
    Text(
        text = stringResource(titleRes),
        style = MaterialTheme.typography.title2,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = HEADER_VERTICAL_PADDING),
        textAlign = TextAlign.Center
    )
}

@Composable
private fun PickerEmptyContent(kind: WearTileKind, filtered: Boolean) {
    val emptyRes = when {
        filtered -> R.string.wear_streams_empty_filtered
        kind == WearTileKind.RESOURCE -> R.string.wear_tile_picker_empty_resource
        kind == WearTileKind.STREAM -> R.string.wear_tile_picker_empty_stream
        else -> R.string.wear_tile_favourites_empty
    }
    Text(
        text = stringResource(emptyRes),
        style = MaterialTheme.typography.body2,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = EMPTY_VERTICAL_PADDING),
        textAlign = TextAlign.Center
    )
}
