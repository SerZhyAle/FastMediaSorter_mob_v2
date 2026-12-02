package com.sza.fastmediasorter.wear.ui.network

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavController
import androidx.wear.compose.foundation.lazy.ScalingLazyListScope
import androidx.wear.compose.foundation.lazy.ScalingLazyListState
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.material.Icon
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.PositionIndicator
import androidx.wear.compose.material.Text
import com.sza.fastmediasorter.wear.R
import com.sza.fastmediasorter.wear.domain.browse.BrowseCategoryCatalog
import com.sza.fastmediasorter.wear.domain.browse.WearSourceEmptyReason
import com.sza.fastmediasorter.wear.domain.model.NetworkBasePath
import com.sza.fastmediasorter.wear.domain.model.NetworkSource
import com.sza.fastmediasorter.wear.domain.model.WearBrowseCategory
import com.sza.fastmediasorter.wear.domain.model.WearThumbnail
import com.sza.fastmediasorter.wear.domain.model.WearViewMode
import com.sza.fastmediasorter.wear.ui.common.BrowseCategoryPresentation
import com.sza.fastmediasorter.wear.ui.common.CellCaption
import com.sza.fastmediasorter.wear.ui.common.LocalWearCaptionGroup
import com.sza.fastmediasorter.wear.ui.common.SingleColumnTileCell
import com.sza.fastmediasorter.wear.ui.common.ThumbnailCell
import com.sza.fastmediasorter.wear.ui.common.WEAR_LIST_NO_ANCHOR
import com.sza.fastmediasorter.wear.ui.common.WearListColumn
import com.sza.fastmediasorter.wear.ui.common.WearScreenScaffold
import com.sza.fastmediasorter.wear.ui.common.WearStateBlock
import com.sza.fastmediasorter.wear.ui.common.WearStateKind
import com.sza.fastmediasorter.wear.ui.common.rememberWearCaptionGroup
import com.sza.fastmediasorter.wear.ui.common.rememberWearListState
import com.sza.fastmediasorter.wear.ui.common.rememberWidestCaptionWordDp
import com.sza.fastmediasorter.wear.ui.common.wearListRowWidth
import com.sza.fastmediasorter.wear.ui.navigation.WearRoutes
import com.sza.fastmediasorter.wear.ui.network.viewmodel.NetworkSourceMediaTypeViewModel
import com.sza.fastmediasorter.wear.ui.settings.SettingsViewModel
import com.sza.fastmediasorter.wear.ui.settings.allowedContentTypes
import com.sza.fastmediasorter.wear.util.GridColumnFit

private const val SINGLE_COLUMN = 1

/** A two-word label breaks between its words in a cell rather than being cut to one line (S4469). */
private const val CATEGORY_CAPTION_LINES = 2
private val GRID_GAP = GridColumnFit.DEFAULT_GAP_DP.dp
private val TITLE_VERTICAL_PADDING = 12.dp

/**
 * S1829: the media type a network source is opened under.
 *
 * Until this screen existed, [NetworkSourcesScreen] was the only way into a network source and it
 * passed a hard-coded "music", so images and video on SMB/FTP/SFTP were unreachable from the watch
 * even though the code that lists and plays them was already written. The type could not come from
 * anywhere else: unlike the watch's own media and the phone's, a network origin holds many containers,
 * so its type belongs to the source the user picked rather than to the origin.
 *
 * The same three settings that hide a category on [com.sza.fastmediasorter.wear.ui.home.LocalHomeScreen]
 * hide it here, so a watch with video turned off never offers a route into a list it would refuse to
 * fill.
 *
 * S2130: this was the one category screen that consulted no visual owner at all - it drew Material's
 * own icons with no tone, so the same category was a different colour here than two taps away. It now
 * asks the same two objects its siblings do for its composition and for its appearance.
 */
@Composable
fun NetworkSourceMediaTypeScreen(
    navController: NavController,
    sourceId: String,
    sourceName: String,
    mediaTypeViewModel: NetworkSourceMediaTypeViewModel = hiltViewModel(),
    settingsViewModel: SettingsViewModel = hiltViewModel()
) {
    val settings by settingsViewModel.uiState.collectAsStateWithLifecycle()
    val source by mediaTypeViewModel.source.collectAsStateWithLifecycle()
    // No opening anchor (S4469): the list is the source's name over at most two or three rows of
    // categories, so all of it fits the glass and the anchor only scrolls the name off the top edge.
    val listState = rememberWearListState(
        initialCenterItemIndex = WEAR_LIST_NO_ANCHOR,
        positionKey = "source_media_type/$sourceId"
    )
    val stateScrollState = rememberScrollState()

    val categories = remember(source, settings.allowedContentTypes()) {
        BrowseCategoryCatalog.categoriesForSource(
            source = source,
            allowedTypes = settings.allowedContentTypes()
        )
    }

    // A choice between one option is not a choice. Pass straight through and drop this screen from the
    // back stack, so Back returns to the source list rather than to a step that decided nothing.
    LaunchedEffect(categories, sourceId) {
        val only = categories.singleOrNull() ?: return@LaunchedEffect
        navController.navigate(routeFor(only, sourceId, sourceName, source)) {
            popUpTo(WearRoutes.SOURCE_MEDIA_TYPE_PATTERN) { inclusive = true }
        }
    }

    WearScreenScaffold(
        contentPadding = PaddingValues(0.dp),
        scrollState = listState,
        // S2754: with no category to list the state block is what scrolls, so the indicator follows it.
        positionIndicator = {
            if (categories.isEmpty()) {
                PositionIndicator(stateScrollState)
            } else {
                PositionIndicator(listState)
            }
        }
    ) {
        if (categories.isEmpty()) {
            // No retry: the list is empty because a settings read succeeded and returned an answer,
            // so repeating that read would return the same one. S2640: which answer it was decides
            // the message - a source allowed only binary file kinds is not a switched-off setting,
            // and naming settings for it sends the wearer somewhere with nothing to change.
            val reason = BrowseCategoryCatalog.emptyReasonForSource(
                source = source,
                allowedTypes = settings.allowedContentTypes()
            )
            WearStateBlock(
                kind = WearStateKind.EMPTY,
                message = stringResource(messageFor(reason)),
                onBack = { navController.popBackStack() },
                scrollState = stateScrollState
            )
            return@WearScreenScaffold
        }

        CategoryGrid(
            sourceName = sourceName,
            categories = categories,
            viewMode = settings.viewMode,
            listState = listState,
            onCategoryClick = { category ->
                navController.navigate(routeFor(category, sourceId, sourceName, source))
            }
        )
    }
}

/**
 * The source's name over its categories, drawn as one grid whose captions share a size (S4469).
 *
 * The column count comes from the width this composable actually gets, never from the mode name - the
 * same rule the other browse screens apply, so this step cannot drift from them. The second step gives
 * the longest label a cell it fits in: the tap-target rule alone left "Изображения" a 54 dp cell for a
 * 74 dp word, which the caption then cut to "Изображен..".
 */
@Composable
private fun CategoryGrid(
    sourceName: String,
    categories: List<WearBrowseCategory>,
    viewMode: WearViewMode,
    listState: ScalingLazyListState,
    onCategoryClick: (WearBrowseCategory) -> Unit
) {
    val labels = categories.map { category -> stringResource(BrowseCategoryPresentation.labelFor(category)) }
    val captionGroup = rememberWearCaptionGroup(labels)
    val widestLabelDp = rememberWidestCaptionWordDp(labels)
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val rowWidthDp = wearListRowWidth(maxWidth).value.toInt()
        val columns = GridColumnFit.columnsFittingLabel(
            columns = GridColumnFit.columnsFor(viewMode, rowWidthDp),
            availableWidthDp = rowWidthDp,
            widestLabelDp = widestLabelDp
        )
        CompositionLocalProvider(LocalWearCaptionGroup provides captionGroup) {
            WearListColumn(
                modifier = Modifier.fillMaxSize(),
                state = listState
            ) {
                item {
                    Text(
                        text = sourceName,
                        style = MaterialTheme.typography.title3,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = TITLE_VERTICAL_PADDING),
                        textAlign = TextAlign.Center
                    )
                }

                categoryItems(
                    categories = categories,
                    columns = columns,
                    onCategoryClick = onCategoryClick
                )
            }
        }
    }
}

/**
 * S2694: where a chosen category goes.
 *
 * Every media token opens the flat listing it always did; the browse token opens the folder walk,
 * which is a different route with a different argument shape - it carries a level address, not a
 * media type. The entry level is the source's own base path put through the one normalisation rule
 * the flat listing already uses, so the walk and the listing cannot disagree about where a share
 * starts. A source still loading answers null, and the browse token then has no level to open, so
 * the flat route stays the fallback rather than a crash.
 */
private fun routeFor(
    category: WearBrowseCategory,
    sourceId: String,
    sourceName: String,
    source: NetworkSource?
): String {
    if (category.token != BrowseCategoryCatalog.TOKEN_BROWSE || source == null) {
        return WearRoutes.browseSource(category.token, sourceId, sourceName)
    }
    val entryPath = NetworkBasePath.normalize(source.basePath, source.type, source.shareName)
    return WearRoutes.networkFolder(sourceId = sourceId, path = entryPath, sourceName = sourceName)
}

/**
 * S2640: the string that names why this source offers nothing.
 *
 * [WearSourceEmptyReason.NONE] cannot reach here - the caller tested the list first - but it is an
 * ordinary member of the enum and answering it with the settings message keeps the mapping total
 * rather than throwing on a state that is merely unreachable.
 */
private fun messageFor(reason: WearSourceEmptyReason): Int = when (reason) {
    WearSourceEmptyReason.SOURCE_TYPES_UNSUPPORTED -> R.string.wear_media_types_source_unsupported
    WearSourceEmptyReason.TYPES_DISABLED_IN_SETTINGS,
    WearSourceEmptyReason.NONE -> R.string.wear_media_types_all_disabled
}

private fun ScalingLazyListScope.categoryItems(
    categories: List<WearBrowseCategory>,
    columns: Int,
    onCategoryClick: (WearBrowseCategory) -> Unit
) {
    if (columns == SINGLE_COLUMN) {
        items(categories) { category ->
            CategoryChip(category = category, onClick = { onCategoryClick(category) })
        }
    } else {
        items(categories.chunked(columns)) { rowCategories ->
            CategoryRow(
                categories = rowCategories,
                columns = columns,
                onCategoryClick = onCategoryClick
            )
        }
    }
}

@Composable
private fun CategoryChip(
    category: WearBrowseCategory,
    onClick: () -> Unit
) {
    val label = stringResource(BrowseCategoryPresentation.labelFor(category))
    SingleColumnTileCell(
        thumbnail = WearThumbnail.Unavailable,
        caption = label,
        onClick = onClick,
        fallback = { glyphModifier ->
            Icon(
                painter = painterResource(BrowseCategoryPresentation.glyphFor(category)),
                contentDescription = null,
                modifier = glyphModifier,
                tint = BrowseCategoryPresentation.tintFor(category.type)
            )
        }
    )
}

/** A short row is padded with empty weights so its cells keep the width of a full row's cells. */
@Composable
private fun CategoryRow(
    categories: List<WearBrowseCategory>,
    columns: Int,
    onCategoryClick: (WearBrowseCategory) -> Unit
) {
    com.sza.fastmediasorter.wear.ui.common.CenteredGridRow(
        columns = columns,
        itemCount = categories.size,
        gap = GRID_GAP
    ) {
        categories.forEach { category ->
            CategoryCell(
                category = category,
                modifier = Modifier.weight(1f),
                onClick = { onCategoryClick(category) }
            )
        }
    }
}

@Composable
private fun CategoryCell(
    category: WearBrowseCategory,
    modifier: Modifier,
    onClick: () -> Unit
) {
    val label = stringResource(BrowseCategoryPresentation.labelFor(category))
    ThumbnailCell(
        thumbnail = WearThumbnail.Unavailable,
        caption = label,
        onClick = onClick,
        modifier = modifier,
        captionLayout = CellCaption(maxLines = CATEGORY_CAPTION_LINES)
    ) { glyphModifier ->
        Icon(
            painter = painterResource(BrowseCategoryPresentation.glyphFor(category)),
            contentDescription = null,
            modifier = glyphModifier,
            tint = BrowseCategoryPresentation.tintFor(category.type)
        )
    }
}
