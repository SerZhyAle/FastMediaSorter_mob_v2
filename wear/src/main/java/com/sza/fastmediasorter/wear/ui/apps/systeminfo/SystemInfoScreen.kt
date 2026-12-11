package com.sza.fastmediasorter.wear.ui.apps.systeminfo

import androidx.annotation.StringRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.BatteryStd
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.foundation.lazy.ScalingLazyListState
import androidx.wear.compose.foundation.lazy.itemsIndexed
import androidx.wear.compose.material.CircularProgressIndicator
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.PositionIndicator
import androidx.wear.compose.material.Text
import com.sza.fastmediasorter.wear.R
import com.sza.fastmediasorter.wear.domain.model.WearSystemInfoField
import com.sza.fastmediasorter.wear.domain.model.WearSystemInfoSection
import com.sza.fastmediasorter.wear.domain.model.WearSystemInfoValue
import com.sza.fastmediasorter.wear.ui.common.LocalWearListPositions
import com.sza.fastmediasorter.wear.ui.common.LocalWearSectionExpansion
import com.sza.fastmediasorter.wear.ui.common.LocalWearTileEven
import com.sza.fastmediasorter.wear.ui.common.WearActionButton
import com.sza.fastmediasorter.wear.ui.common.WearInformationRow
import com.sza.fastmediasorter.wear.ui.common.WearInformationRowGestures
import com.sza.fastmediasorter.wear.ui.common.WearListColumn
import com.sza.fastmediasorter.wear.ui.common.WearReportDivider
import com.sza.fastmediasorter.wear.ui.common.WearScreenScaffold
import com.sza.fastmediasorter.wear.ui.common.WearSectionExpansionStore
import com.sza.fastmediasorter.wear.ui.common.WearSettingsItem
import com.sza.fastmediasorter.wear.ui.common.WearSettingsRow
import com.sza.fastmediasorter.wear.ui.common.WearViewportAnchor
import com.sza.fastmediasorter.wear.ui.common.WearViewportStore
import com.sza.fastmediasorter.wear.ui.common.findAnchorRow
import com.sza.fastmediasorter.wear.ui.common.packSettingsRows
import com.sza.fastmediasorter.wear.ui.common.rememberWearListState
import com.sza.fastmediasorter.wear.ui.common.rowAnchorKeys
import com.sza.fastmediasorter.wear.util.GridColumnFit
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first

/**
 * The key this screen's list position and its open sections are remembered under (S2543, S2806).
 *
 * The enumerated fields inside a section take a key of their own: both halves are addressed by a string
 * resource id, and one shared namespace would let a field label that happens to equal a section title
 * open the wrong half.
 */
private const val SYSTEM_INFO_SCREEN_KEY = "apps/systeminfo"
private const val SYSTEM_INFO_FIELDS_KEY = "apps/systeminfo/fields"

private const val TWO_COLUMN_MIN_SCREEN_WIDTH_DP = 225

private val TITLE_BOTTOM_PADDING = 8.dp

// Keeps wrapped title lines off the curved bezel of a round watch face.
private val TITLE_HORIZONTAL_INSET = 12.dp
private val HEADER_MARKER_SIZE = 16.dp
private val HEADER_MARKER_GAP = 8.dp
private val ROW_VERTICAL_PADDING = 4.dp

// The marker's corners as fractions of its square: a triangle half as deep as it is wide, centred in the box.
private const val MARKER_NEAR = 0.25f
private const val MARKER_MID = 0.5f
private const val MARKER_FAR = 0.75f
private val CHIP_GAP = 8.dp
private val CHIP_CORNER = 4.dp
private val CHIP_HORIZONTAL_PADDING = 8.dp
private val CHIP_VERTICAL_PADDING = 6.dp

/** The items above the report rows once it has loaded: title, Refresh, Send to phone, and Battery. */
private const val SYSTEM_INFO_LEADING_ITEMS = 4

/**
 * What the watch can say about itself, in the same shape the phone's report uses: a section title, then
 * name-value pairs. The pair is stacked rather than written on one line - a watch has no room for
 * "label: value" without truncating one half of it.
 *
 * Reached from Applications rather than from Settings (S2008): it configures nothing, it reports what
 * this watch is, which is what the Applications section holds.
 */
@Composable
fun SystemInfoScreen(
    onOpenBatteryStatus: () -> Unit = {},
    viewModel: SystemInfoViewModel = hiltViewModel(),
    listState: ScalingLazyListState = rememberWearListState(
        positionKey = SYSTEM_INFO_SCREEN_KEY,
        restored = rememberRestoresPersistedViewport()
    )
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current.applicationContext
    val keyOf: (Int) -> String = remember(context) { { id -> context.resources.getResourceEntryName(id) } }
    var activatedKey by remember { mutableStateOf<String?>(null) }
    // Kept outside the composition rather than in it: a ScalingLazyColumn recycles the composition of a
    // row scrolled off the screen and navigation destroys the screen outright, so state held in either
    // place would collapse a group the user had opened. A local store stands in where no memory is
    // provided - previews and unit tests - so the screen still works, it just forgets on exit.
    val expansion = LocalWearSectionExpansion.current ?: remember { WearSectionExpansionStore() }
    val configuration = LocalConfiguration.current
    val columns = if (configuration.screenWidthDp >= TWO_COLUMN_MIN_SCREEN_WIDTH_DP) 2 else 1
    // Built here, in the screen's own recompose scope, rather than inside the list content lambda: the
    // expansion reads must invalidate something that rebuilds the whole item list, and a lazy list's
    // content lambda is not that scope.
    val rows = packSettingsRows(
        reportItems(uiState.sections, expansion, keyOf) { key -> activatedKey = key },
        columns
    )
    SystemInfoViewportEffects(
        listState = listState,
        rowKeys = rows.map(::rowAnchorKeys),
        ready = !uiState.loading,
        activatedKey = activatedKey,
        onActivatedHandled = { activatedKey = null }
    )

    WearScreenScaffold(
        contentPadding = PaddingValues(0.dp),
        scrollState = listState,
        positionIndicator = { PositionIndicator(listState) }
    ) {
        WearListColumn(
            modifier = Modifier.fillMaxSize(),
            state = listState,
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            item {
                Text(
                    text = stringResource(R.string.system_info_title),
                    style = MaterialTheme.typography.title2,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = TITLE_HORIZONTAL_INSET)
                        .padding(bottom = TITLE_BOTTOM_PADDING),
                    textAlign = TextAlign.Center
                )
            }
            if (uiState.loading) {
                item { SystemInfoLoadingRow() }
            } else {
                item { RefreshButton(enabled = !uiState.refreshing, onClick = viewModel::refresh) }
                item {
                    SendToPhoneButton(
                        enabled = !uiState.sending && uiState.sections.isNotEmpty(),
                        outcomeRes = uiState.sendOutcomeRes,
                        sending = uiState.sending,
                        onClick = viewModel::sendToPhone
                    )
                }
                item { BatteryStatusButton(onClick = onOpenBatteryStatus) }
            }
            itemsIndexed(rows) { rowIndex, row ->
                WearSettingsRow(row = row, rowIndex = rowIndex)
            }
        }
    }
}

/**
 * True when this composition opens in a fresh process with a viewport saved by an earlier launch. Within one
 * process the in-memory position store already restores the list, and two restores would fight.
 */
@Composable
private fun rememberRestoresPersistedViewport(): Boolean {
    val context = LocalContext.current.applicationContext
    val positions = LocalWearListPositions.current
    return remember(context, positions) {
        positions?.peek(SYSTEM_INFO_SCREEN_KEY) == null && WearViewportStore(context).hasSaved(SYSTEM_INFO_SCREEN_KEY)
    }
}

/**
 * Viewport memory of the report (COLLAPSIBLE-GROUP section 4 rules 2 and 7): the activated header's row is
 * brought back to the middle after its group opens or closes, a viewport saved by an earlier launch comes back
 * once the report is on screen, and the center row's anchor is saved whenever scrolling settles. A missing
 * anchor restores nothing, and restoring writes nothing.
 */
@Composable
private fun SystemInfoViewportEffects(
    listState: ScalingLazyListState,
    rowKeys: List<List<String>>,
    ready: Boolean,
    activatedKey: String?,
    onActivatedHandled: () -> Unit
) {
    val context = LocalContext.current.applicationContext
    val store = remember(context) { WearViewportStore(context) }
    val restoresPersisted = rememberRestoresPersistedViewport()
    val currentRowKeys by rememberUpdatedState(rowKeys)

    LaunchedEffect(activatedKey, rowKeys) {
        val key = activatedKey ?: return@LaunchedEffect
        val index = findAnchorRow(rowKeys, key)
        if (index >= 0) {
            listState.scrollToItem(index + SYSTEM_INFO_LEADING_ITEMS)
        }
        onActivatedHandled()
    }

    LaunchedEffect(ready) {
        if (!ready) {
            return@LaunchedEffect
        }
        val saved = if (restoresPersisted) store.load(SYSTEM_INFO_SCREEN_KEY) else null
        val index = saved?.let { findAnchorRow(currentRowKeys, it.key) } ?: -1
        if (saved != null && index >= 0) {
            snapshotFlow { listState.layoutInfo.totalItemsCount }.first { it > index + SYSTEM_INFO_LEADING_ITEMS }
            listState.scrollToItem(index + SYSTEM_INFO_LEADING_ITEMS, saved.offset)
        }
        snapshotFlow { listState.isScrollInProgress }
            .filter { scrolling -> !scrolling }
            .collect {
                val row = listState.centerItemIndex - SYSTEM_INFO_LEADING_ITEMS
                currentRowKeys.getOrNull(row)?.firstOrNull()?.let { key ->
                    store.save(SYSTEM_INFO_SCREEN_KEY, WearViewportAnchor(key, listState.centerItemScrollOffset))
                }
            }
    }
}

@Composable
private fun SystemInfoLoadingRow() {
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(24.dp),
            strokeWidth = 2.dp
        )
        Text(
            text = stringResource(R.string.system_info_loading),
            style = MaterialTheme.typography.caption1,
            modifier = Modifier.padding(top = ROW_VERTICAL_PADDING),
            textAlign = TextAlign.Center
        )
    }
}

@Composable
private fun BatteryStatusButton(onClick: () -> Unit) {
    Column(modifier = Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        WearActionButton(
            label = stringResource(R.string.wear_battery_status_title),
            icon = Icons.Default.BatteryStd,
            enabled = true,
            onClick = onClick
        )
    }
}

/**
 * A button rather than a pull-to-refresh gesture: wear-compose is pinned at 1.2.1 here, which ships no
 * pull-to-refresh, and the vertical drag on this screen already belongs to the report's own scroll.
 */
@Composable
private fun RefreshButton(enabled: Boolean, onClick: () -> Unit) {
    Column(modifier = Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        WearActionButton(
            label = stringResource(R.string.system_info_refresh),
            icon = Icons.Default.Refresh,
            enabled = enabled,
            onClick = onClick
        )
    }
}

/**
 * Sends the report on screen to the paired phone, and says underneath what came of it (S3108).
 *
 * The outcome is a line of text rather than a toast or a dialog: the watch has no Snackbar host, and
 * the strategic risk list names a button that works silently as the thing this action must not be.
 */
@Composable
private fun SendToPhoneButton(
    enabled: Boolean,
    outcomeRes: Int?,
    sending: Boolean,
    onClick: () -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        WearActionButton(
            label = stringResource(
                if (sending) R.string.system_info_send_sending else R.string.system_info_send_to_phone
            ),
            icon = Icons.AutoMirrored.Filled.Send,
            enabled = enabled,
            onClick = onClick
        )
        if (outcomeRes != null && !sending) {
            Text(
                text = stringResource(outcomeRes),
                style = MaterialTheme.typography.caption3,
                color = MaterialTheme.colors.onSurfaceVariant,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = ROW_VERTICAL_PADDING),
                textAlign = TextAlign.Center
            )
        }
    }
}

/**
 * The report as one flat list, where a section title is what breaks the packing.
 *
 * `packSettingsRows` flushes its current run at every full-width item, so marking each title
 * full-width groups the fields under it without the packer learning what a section is (S2008).
 *
 * A collapsed section contributes its title and nothing else (S2806). The fields are left OUT of the
 * list rather than hidden by a modifier: a ScalingLazyColumn counts items, so a hidden row would still
 * be one crown notch to scroll past, which is the very cost this screen was reported for.
 *
 * Since S3108 a RUN of consecutive collapsed sections contributes one item between them all - a cloud
 * of chips, each the width of its own title, wrapping as many to a row as fit. An open section leaves
 * the cloud and takes its own row so its fields still sit under their own heading; collecting every
 * heading into one block at the top would have separated the two and needed a second mechanism to say
 * where the open one is.
 */
private fun reportItems(
    sections: List<WearSystemInfoSection>,
    expansion: WearSectionExpansionStore,
    keyOf: (Int) -> String,
    onActivated: (String) -> Unit
): List<WearSettingsItem> = buildList {
    fun toggleSection(titleRes: Int) {
        expansion.toggle(SYSTEM_INFO_SCREEN_KEY, titleRes)
        onActivated(sectionAnchorKey(keyOf, titleRes))
    }

    val collapsed = mutableListOf<WearSystemInfoSection>()

    fun divide() {
        if (isNotEmpty()) {
            add(WearSettingsItem(fullWidth = true) { WearReportDivider() })
        }
    }

    fun flushCollapsed() {
        if (collapsed.isEmpty()) {
            return
        }
        val cloud = collapsed.toList()
        collapsed.clear()
        divide()
        add(
            WearSettingsItem(
                fullWidth = true,
                keys = cloud.map { sectionAnchorKey(keyOf, it.titleRes) }
            ) {
                SectionChipCloud(sections = cloud, onToggle = ::toggleSection)
            }
        )
    }

    sections.forEach { section ->
        if (!expansion.isExpanded(SYSTEM_INFO_SCREEN_KEY, section.titleRes)) {
            collapsed += section
            return@forEach
        }
        flushCollapsed()
        divide()
        add(
            WearSettingsItem(fullWidth = true, keys = listOf(sectionAnchorKey(keyOf, section.titleRes))) {
                SectionTitle(
                    titleRes = section.titleRes,
                    hiddenCount = null,
                    open = true,
                    onToggle = { toggleSection(section.titleRes) }
                )
            }
        )
        addAll(sectionBody(section, expansion, keyOf))
    }
    flushCollapsed()
}

private fun sectionAnchorKey(keyOf: (Int) -> String, titleRes: Int): String = "s:${keyOf(titleRes)}"

/** The fields of one open section, in the shapes the packer understands. */
private fun sectionBody(
    section: WearSystemInfoSection,
    expansion: WearSectionExpansionStore,
    keyOf: (Int) -> String
): List<WearSettingsItem> = buildList {
    val emptyReasonRes = section.emptyReasonRes
    if (section.fields.isEmpty() && emptyReasonRes != null) {
        add(WearSettingsItem(fullWidth = true) { SectionEmptyReason(emptyReasonRes) })
    }
    section.fields.forEach { field ->
        val enumerated = field.value as? WearSystemInfoValue.Enumerated
        val keys = listOf("f:${keyOf(section.titleRes)}/${keyOf(field.labelRes)}")
        if (enumerated == null) {
            add(
                WearSettingsItem(fullWidth = false, keys = keys) { narrow ->
                    SystemInfoRow(field = field, narrow = narrow)
                }
            )
        } else {
            add(
                WearSettingsItem(fullWidth = true, keys = keys) { narrow ->
                    EnumeratedRow(
                        field = field,
                        entries = enumerated.entries,
                        open = expansion.isExpanded(SYSTEM_INFO_FIELDS_KEY, field.labelRes),
                        onToggle = { expansion.toggle(SYSTEM_INFO_FIELDS_KEY, field.labelRes) },
                        narrow = narrow
                    )
                }
            )
        }
    }
}

/**
 * A set shown as its size, opening into the list on tap.
 *
 * The collapsed value is the bare count: the label beside it already names what is counted, so no
 * plural form and no format string is needed in any of the thirteen declared locales.
 */
@Composable
private fun EnumeratedRow(
    field: WearSystemInfoField,
    entries: List<String>,
    open: Boolean,
    onToggle: () -> Unit,
    narrow: Boolean = false
) {
    val hint = stringResource(
        if (open) R.string.system_info_collapse_hint else R.string.system_info_expand_hint
    )
    val state = disclosureState(open)
    Column(modifier = Modifier.fillMaxWidth()) {
        WearInformationRow(
            labelRes = field.labelRes,
            value = entries.size.toString(),
            accessibilitySuffix = hint,
            accentColor = accentColor(field),
            narrow = narrow,
            gestures = WearInformationRowGestures(
                onClick = onToggle,
                // The visible value is a count, so the default "label: 37" would put a digit in the
                // clipboard for a row the user opened precisely to read the thirty-seven entries.
                copyText = entries.joinToString(separator = "\n"),
                toggledState = state
            )
        )
        if (open) {
            entries.forEach { entry ->
                Text(
                    text = entry,
                    style = MaterialTheme.typography.caption3,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = ROW_VERTICAL_PADDING),
                    textAlign = TextAlign.Center
                )
            }
        }
    }
}

/** The state a screen reader speaks for anything on this screen that opens and closes. */
@Composable
private fun disclosureState(open: Boolean): String = stringResource(
    if (open) R.string.system_info_state_expanded else R.string.system_info_state_collapsed
)

/**
 * A section this watch cannot fill says why, instead of leaving the report a different length on every
 * device (S2165, on the form S2156 settled and S2130 established here before it).
 */
@Composable
private fun SectionEmptyReason(@StringRes reasonRes: Int) {
    Text(
        text = stringResource(reasonRes),
        style = MaterialTheme.typography.caption2,
        color = MaterialTheme.colors.onSurfaceVariant,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = ROW_VERTICAL_PADDING),
        textAlign = TextAlign.Center
    )
}

/**
 * Every closed section of a run, laid out as a wrapping cloud of chips.
 *
 * `FlowRow` rather than the report's own two-column packer: the packer divides the width equally,
 * which is what put one heading on each line in the first place, and a heading is short enough that
 * several of them fit a watch row when each is allowed its own width.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SectionChipCloud(sections: List<WearSystemInfoSection>, onToggle: (Int) -> Unit) {
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(CHIP_GAP, Alignment.CenterHorizontally),
        verticalArrangement = Arrangement.spacedBy(CHIP_GAP)
    ) {
        sections.forEach { section ->
            SectionChip(
                titleRes = section.titleRes,
                hiddenCount = section.fields.size,
                onToggle = { onToggle(section.titleRes) }
            )
        }
    }
}

/**
 * One closed section as a rectangle the width of its own name.
 *
 * Rectangular rather than the stadium shape of a Wear chip, and drawn as a plain surface rather than
 * with `CompactChip`: a chip stretches to a minimum width that would leave four of these looking like
 * four equal buttons, which is the layout the cloud exists to replace.
 *
 * The product draws this header itself, so it keeps the COLLAPSIBLE-GROUP geometry like [SectionTitle]
 * does (S4632): the closed-state marker leads the caption, 8 dp before it, and one `clickable` over the
 * whole chip is at least the 48 dp touch baseline high and wide, so the surface a finger can hit is not
 * the caption's few dp. A caption that wraps grows the chip instead of clipping.
 *
 * The size floor and the clickable are applied before the padding so the padding is part of the touch
 * target.
 */
@Composable
private fun SectionChip(titleRes: Int, hiddenCount: Int, onToggle: () -> Unit) {
    val title = stringResource(titleRes)
    val hint = stringResource(R.string.system_info_expand_hint)
    val state = disclosureState(open = false)
    val color = MaterialTheme.colors.primary
    Row(
        modifier = Modifier
            .heightIn(min = GridColumnFit.DEFAULT_MIN_TARGET_DP.dp)
            .widthIn(min = GridColumnFit.DEFAULT_MIN_TARGET_DP.dp)
            .clip(RoundedCornerShape(CHIP_CORNER))
            .background(MaterialTheme.colors.surface)
            .clickable(role = Role.Button) {
                onToggle()
            }
            .padding(horizontal = CHIP_HORIZONTAL_PADDING, vertical = CHIP_VERTICAL_PADDING)
            .semantics {
                contentDescription = "$title. $hint"
                stateDescription = state
            },
        horizontalArrangement = Arrangement.spacedBy(HEADER_MARKER_GAP),
        verticalAlignment = Alignment.CenterVertically
    ) {
        GroupStateMarker(open = false, color = color)
        Text(
            text = "$title ($hiddenCount)",
            style = MaterialTheme.typography.caption2,
            color = color,
            textAlign = TextAlign.Start
        )
    }
}

/**
 * The section heading, which is also the control that opens and closes the section (S2806).
 *
 * A closed section carries the number of lines it is holding back: without it the report reads as a
 * list of empty headings and gives no reason to open any particular one. The count is written as a
 * bare number in brackets, so the thirteen declared locales need no new string for it.
 *
 * The product draws this header itself, so it keeps the COLLAPSIBLE-GROUP geometry that a toolkit
 * component would be excused from (S4628): the state marker leads the caption at the reading-start side
 * of the item the list already insets from the glass, and one `clickable` over the whole row - marker,
 * caption and the empty space beside it - is at least the 48 dp touch baseline high. A caption that
 * wraps grows the row instead of clipping.
 *
 * The clickable is applied before the padding so the padding is part of the touch target.
 */
@Composable
private fun SectionTitle(titleRes: Int, hiddenCount: Int?, open: Boolean, onToggle: () -> Unit) {
    val title = stringResource(titleRes)
    val hint = stringResource(
        if (open) R.string.system_info_collapse_hint else R.string.system_info_expand_hint
    )
    val state = disclosureState(open)
    val color = MaterialTheme.colors.primary
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = GridColumnFit.DEFAULT_MIN_TARGET_DP.dp)
            .clickable(role = Role.Button) {
                onToggle()
            }
            .padding(vertical = ROW_VERTICAL_PADDING)
            .semantics {
                contentDescription = "$title. $hint"
                stateDescription = state
            },
        horizontalArrangement = Arrangement.spacedBy(HEADER_MARKER_GAP),
        verticalAlignment = Alignment.CenterVertically
    ) {
        GroupStateMarker(open = open, color = color)
        Text(
            text = if (hiddenCount == null) title else "$title ($hiddenCount)",
            style = MaterialTheme.typography.title3.copy(fontWeight = FontWeight.Bold),
            color = color,
            modifier = Modifier.weight(1f),
            textAlign = TextAlign.Start
        )
    }
}

/**
 * The state marker of a group header: a filled triangle, down when the group is open and toward the
 * reading end when it is closed, so left in a right-to-left layout (COLLAPSIBLE-GROUP section 3 rule 2).
 *
 * Drawn as a vector at its real size rather than typed as an arrow character, which a font or the bidi
 * engine may substitute. It is decoration for a screen reader: the row's description already names the
 * state through the expand or collapse hint.
 */
@Composable
private fun GroupStateMarker(open: Boolean, color: Color) {
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    Canvas(modifier = Modifier.size(HEADER_MARKER_SIZE)) {
        drawPath(path = markerPath(open = open, rtl = rtl), color = color)
    }
}

private fun DrawScope.markerPath(open: Boolean, rtl: Boolean): Path {
    val width = size.width
    val height = size.height
    return Path().apply {
        when {
            open -> {
                moveTo(0f, height * MARKER_NEAR)
                lineTo(width, height * MARKER_NEAR)
                lineTo(width * MARKER_MID, height * MARKER_FAR)
            }
            rtl -> {
                moveTo(width * MARKER_FAR, 0f)
                lineTo(width * MARKER_FAR, height)
                lineTo(width * MARKER_NEAR, height * MARKER_MID)
            }
            else -> {
                moveTo(width * MARKER_NEAR, 0f)
                lineTo(width * MARKER_NEAR, height)
                lineTo(width * MARKER_FAR, height * MARKER_MID)
            }
        }
        close()
    }
}

@Composable
private fun valueOf(field: WearSystemInfoField): String = when (val fieldValue = field.value) {
    is WearSystemInfoValue.Text -> fieldValue.text
    is WearSystemInfoValue.Label -> stringResource(fieldValue.res)
    is WearSystemInfoValue.Formatted -> stringResource(fieldValue.res, fieldValue.value)
    // Never reached: an Enumerated field is routed to EnumeratedRow before this point. The branch
    // exists so that a future value shape fails to compile here instead of falling through silently.
    is WearSystemInfoValue.Enumerated -> fieldValue.entries.size.toString()
}

@Composable
private fun accentColor(field: WearSystemInfoField): Color? =
    if (field.accentHint) MaterialTheme.colors.error else null

@Composable
private fun SystemInfoRow(field: WearSystemInfoField, narrow: Boolean = false) {
    val isEven = LocalWearTileEven.current ?: true
    val backgroundColor = if (isEven) {
        MaterialTheme.colors.surface
    } else {
        MaterialTheme.colors.onSurface.copy(alpha = 0.08f)
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(backgroundColor)
            .padding(horizontal = 6.dp, vertical = 4.dp)
    ) {
        WearInformationRow(
            labelRes = field.labelRes,
            value = valueOf(field),
            accentColor = accentColor(field),
            narrow = narrow
        )
    }
}
