package com.sza.fastmediasorter.core.launcher

import com.sza.fastmediasorter.core.launcher.LauncherStarterSets.StarterItem
import com.sza.fastmediasorter.data.model.DeviceProfileType
import com.sza.fastmediasorter.domain.model.launcher.LauncherCellCommand
import com.sza.fastmediasorter.domain.model.launcher.LauncherCellKind
import com.sza.fastmediasorter.domain.model.launcher.LauncherSectionMembership

/**
 * FMSAND-5682: fits a starter desktop to the measured grid of one orientation: scales gadget spans
 * to the grid, folds Screen-0 overflow sections into compact drawers packed side by side on phones,
 * places any section taller than the viewport last so it scrolls cleanly, and keeps Screen 1 open.
 */
object LauncherStarterFitEngine {

    data class SectionSlot(
        val sectionKey: String,
        val items: List<StarterItem>,
    )

    data class FittedStarterPlan(
        val items: List<StarterItem>,
        val foldedSectionTargetsScreen0: Set<String>,
        val screenCount: Int,
    )

    private data class MeasuredSection(
        val slot: SectionSlot,
        val rows: Int,
    )

    private const val NARROW_GRID_MAX_COLUMNS = 4
    private const val COMPACT_WIDE_MAX_COLUMNS = 6
    private const val CLOCK_SPAN_H = 2
    private const val CLOCK_SINGLE_ROW_SPAN_H = 1
    private const val CLOCK_MIN_SPAN_W = 2
    private const val CLOCK_WIDE_MIN_SPAN_W = 4
    private const val TWO_THIRDS_NUM = 2
    private const val TWO_THIRDS_DEN = 3

    private const val DEFAULT_WIDE_SPAN = 2
    private const val SINGLE_SPAN = 1
    private const val TOP_SIDE_SPAN_H = 1
    private const val SINGLE_ROW_MAX_SIDE_SPAN = 4
    private const val SINGLE_ROW_SPLIT_DIVISOR = 3
    private const val SINGLE_ROW_FIVE_COLS = 5
    private const val SINGLE_ROW_FOUR_COLS = 4
    private const val COMPACT_LANDSCAPE_MAX_ROWS = 5
    private const val COMPACT_LANDSCAPE_MIN_COLS = 6

    private const val TRANSLATOR_SPAN_W = 4
    private const val TRANSLATOR_SPAN_H = 3

    private const val LARGE_MAP_MIN_COLUMNS = 8
    private const val LARGE_MAP_MIN_ROWS = 6
    private const val LARGE_MAP_SPAN = 3

    private const val MIN_OPEN_SECTIONS = 1
    private const val SCREEN_ZERO = 0
    private const val SCREEN_ONE = 1

    private val SINGLE_ROW_TOP_PROFILES = setOf(
        DeviceProfileType.TV_MEDIA_BOX,
        DeviceProfileType.CAR_HEAD_UNIT,
    )

    // Large-screen device classes keep every section open. All other profiles are handheld ones,
    // including the hand-picked player, photo-frame and reader profiles a phone can carry, so they
    // fold what does not fit.
    private val ALWAYS_OPEN_PROFILES = setOf(
        DeviceProfileType.HOME_TABLET,
        DeviceProfileType.TV_MEDIA_BOX,
        DeviceProfileType.CAR_HEAD_UNIT,
        DeviceProfileType.VR_HEADSET,
    )

    // Phone folding order matches the owner's arrangement: Gadgets and Resources fold first,
    // Settings joins them as a drawer at the top if needed, leaving Functions open below.
    private val FOLD_PRIORITY = listOf(
        LauncherCellCommand.SECTION_WIDGETS,
        LauncherCellCommand.SECTION_RESOURCES,
        LauncherCellCommand.SECTION_SETTINGS,
    )

    /**
     * FMSAND-6144: true when clock, search and weather share row 0 at 1-row height so media and
     * navigation tiles fit above the fold on TV, car and short landscape screens.
     */
    internal fun usesSingleRowTop(profile: DeviceProfileType, grid: LauncherMeasuredGrid): Boolean =
        profile in SINGLE_ROW_TOP_PROFILES ||
            (grid.safeVisibleRows <= COMPACT_LANDSCAPE_MAX_ROWS && grid.safeColumns >= COMPACT_LANDSCAPE_MIN_COLS)

    /** Scales a gadget's starter footprint to [grid] without narrowing below readable minimums. */
    fun sizeForGrid(
        item: StarterItem,
        grid: LauncherMeasuredGrid,
        profile: DeviceProfileType = DeviceProfileType.PERSONAL_SMARTPHONE,
    ): StarterItem {
        if (item.kind != LauncherCellKind.GADGET) return item
        val cols = grid.safeColumns
        val key = item.target.substringBefore(':')
        return when (key) {
            LauncherGadgetSeedPolicy.KEY_CLOCK,
            LauncherGadgetSeedPolicy.KEY_SEARCH,
            LauncherGadgetSeedPolicy.KEY_WEATHER -> sizeTopGadget(item, key, cols, profile, grid)

            LauncherGadgetSeedPolicy.KEY_TRANSLATOR -> item.copy(
                spanW = TRANSLATOR_SPAN_W,
                spanH = TRANSLATOR_SPAN_H,
            )

            LauncherGadgetSeedPolicy.KEY_GOOGLE_MAPS_LIVE -> {
                val mapSpan = if (cols >= LARGE_MAP_MIN_COLUMNS && grid.safeVisibleRows >= LARGE_MAP_MIN_ROWS) {
                    LARGE_MAP_SPAN
                } else {
                    DEFAULT_WIDE_SPAN
                }
                item.copy(spanW = mapSpan.coerceAtMost(cols), spanH = mapSpan)
            }

            else -> item
        }
    }

    private fun sizeTopGadget(
        item: StarterItem,
        key: String,
        cols: Int,
        profile: DeviceProfileType,
        grid: LauncherMeasuredGrid,
    ): StarterItem = when {
        usesSingleRowTop(profile, grid) -> sizeSingleRowTopGadget(item, key, cols, profile)
        cols <= NARROW_GRID_MAX_COLUMNS -> when (key) {
            LauncherGadgetSeedPolicy.KEY_CLOCK -> item.copy(spanW = cols, spanH = CLOCK_SINGLE_ROW_SPAN_H)
            LauncherGadgetSeedPolicy.KEY_SEARCH ->
                item.copy(spanW = DEFAULT_WIDE_SPAN.coerceAtMost(cols), spanH = TOP_SIDE_SPAN_H)
            else -> item.copy(
                spanW = (cols - DEFAULT_WIDE_SPAN).coerceIn(SINGLE_SPAN, DEFAULT_WIDE_SPAN),
                spanH = TOP_SIDE_SPAN_H,
            )
        }
        key == LauncherGadgetSeedPolicy.KEY_CLOCK -> item.copy(spanW = clockSpanW(cols), spanH = CLOCK_SPAN_H)
        else -> item.copy(
            spanW = (cols - clockSpanW(cols)).coerceAtLeast(SINGLE_SPAN),
            spanH = TOP_SIDE_SPAN_H,
        )
    }

    private fun sizeSingleRowTopGadget(
        item: StarterItem,
        key: String,
        cols: Int,
        profile: DeviceProfileType,
    ): StarterItem {
        if (profile == DeviceProfileType.AUDIO_PLAYER) {
            val clockW = clockSpanW(cols)
            val spanW = if (key == LauncherGadgetSeedPolicy.KEY_CLOCK) {
                clockW
            } else {
                (cols - clockW).coerceAtLeast(SINGLE_SPAN)
            }
            return item.copy(spanW = spanW, spanH = CLOCK_SINGLE_ROW_SPAN_H)
        }
        val (clockW, searchW, weatherW) = when {
            cols <= SINGLE_ROW_FOUR_COLS - 1 -> Triple(DEFAULT_WIDE_SPAN, SINGLE_SPAN, DEFAULT_WIDE_SPAN)
            cols == SINGLE_ROW_FOUR_COLS -> Triple(DEFAULT_WIDE_SPAN, SINGLE_SPAN, SINGLE_SPAN)
            cols == SINGLE_ROW_FIVE_COLS -> Triple(DEFAULT_WIDE_SPAN, DEFAULT_WIDE_SPAN, SINGLE_SPAN)
            else -> {
                val weather = (cols / SINGLE_ROW_SPLIT_DIVISOR).coerceIn(DEFAULT_WIDE_SPAN, SINGLE_ROW_MAX_SIDE_SPAN)
                val search = ((cols - weather) / 2).coerceIn(DEFAULT_WIDE_SPAN, SINGLE_ROW_MAX_SIDE_SPAN)
                val clock = (cols - search - weather).coerceAtLeast(DEFAULT_WIDE_SPAN)
                Triple(clock, search, weather)
            }
        }
        val spanW = when (key) {
            LauncherGadgetSeedPolicy.KEY_CLOCK -> clockW
            LauncherGadgetSeedPolicy.KEY_SEARCH -> searchW
            else -> weatherW
        }
        return item.copy(spanW = spanW.coerceAtMost(cols), spanH = CLOCK_SINGLE_ROW_SPAN_H)
    }

    /** Clock width: full row on <=4 cols, two-thirds on 5-6 cols, half on >=7 cols. */
    internal fun clockSpanW(columns: Int): Int {
        val safeCols = columns.coerceAtLeast(1)
        val raw = when {
            safeCols <= NARROW_GRID_MAX_COLUMNS -> safeCols
            safeCols <= COMPACT_WIDE_MAX_COLUMNS ->
                (safeCols * TWO_THIRDS_NUM / TWO_THIRDS_DEN).coerceAtLeast(CLOCK_MIN_SPAN_W)
            else -> ((safeCols + 1) / 2).coerceAtLeast(CLOCK_WIDE_MIN_SPAN_W)
        }
        return raw.coerceIn(CLOCK_MIN_SPAN_W.coerceAtMost(safeCols), safeCols)
    }

    /** Builds the fitted starter items and Screen-0 folded header targets for [grid]. */
    fun compose(
        profile: DeviceProfileType,
        topItems: List<StarterItem>,
        screen0Sections: List<SectionSlot>,
        screen1Sections: List<SectionSlot>,
        grid: LauncherMeasuredGrid,
        screenCount: Int,
    ): FittedStarterPlan {
        val cols = grid.safeColumns
        val sizedTop = topItems.map { sizeForGrid(it, grid, profile).copy(screenIndex = SCREEN_ZERO) }
        val topRows = measuredRows(sizedTop, cols)

        val measuredScreen0 = screen0Sections
            .filter { it.items.isNotEmpty() }
            .map { slot ->
                val sizedItems = slot.items.map { sizeForGrid(it, grid, profile).copy(screenIndex = SCREEN_ZERO) }
                val block = listOf(sectionHeader(slot.sectionKey, SCREEN_ZERO)) + sizedItems
                MeasuredSection(SectionSlot(slot.sectionKey, sizedItems), measuredRows(block, cols))
            }

        val availableRows = (grid.safeVisibleRows - topRows).coerceAtLeast(MIN_OPEN_SECTIONS)
        val foldedKeys = selectFoldedSections(profile, measuredScreen0, grid, availableRows)

        val foldedOrdered = measuredScreen0.filter { it.slot.sectionKey in foldedKeys }
        val openCandidates = measuredScreen0.filter { it.slot.sectionKey !in foldedKeys }
        val (fittingOpen, tallOpen) = openCandidates.partition { it.rows <= availableRows }
        val orderedScreen0 = foldedOrdered + fittingOpen + tallOpen

        val screen1Emitted = screen1Sections
            .filter { it.items.isNotEmpty() }
            .flatMap { slot ->
                val sizedItems = slot.items.map { sizeForGrid(it, grid, profile).copy(screenIndex = SCREEN_ONE) }
                listOf(sectionHeader(slot.sectionKey, SCREEN_ONE)) + sizedItems
            }

        val screen0Emitted = orderedScreen0.flatMap { section ->
            listOf(sectionHeader(section.slot.sectionKey, SCREEN_ZERO)) + section.slot.items
        }
        val foldedTargets = foldedOrdered.mapTo(linkedSetOf()) {
            LauncherCellCommand.Section(it.slot.sectionKey).encode()
        }
        return FittedStarterPlan(
            items = sizedTop + screen0Emitted + screen1Emitted,
            foldedSectionTargetsScreen0 = foldedTargets,
            screenCount = screenCount.coerceAtLeast(LauncherStarterLayoutRules.MIN_SCREEN_COUNT),
        )
    }

    private fun selectFoldedSections(
        profile: DeviceProfileType,
        sections: List<MeasuredSection>,
        grid: LauncherMeasuredGrid,
        availableRows: Int,
    ): Set<String> {
        fun usedRows(foldedSet: Set<String>): Int =
            grid.drawerRows(foldedSet.size) + sections.filter { it.slot.sectionKey !in foldedSet }.sumOf { it.rows }

        val fitsWithoutFolding = profile in ALWAYS_OPEN_PROFILES ||
            sections.size <= MIN_OPEN_SECTIONS ||
            usedRows(emptySet()) <= availableRows
        if (fitsWithoutFolding) return emptySet()

        val presentKeys = sections.mapTo(mutableSetOf()) { it.slot.sectionKey }
        val folded = linkedSetOf<String>()
        var fits = false
        for (candidate in FOLD_PRIORITY.filter { it in presentKeys }) {
            val remainingOpenCount = sections.count {
                it.slot.sectionKey !in folded && it.slot.sectionKey != candidate
            }
            if (!fits && remainingOpenCount >= MIN_OPEN_SECTIONS) {
                folded.add(candidate)
                fits = usedRows(folded) <= availableRows
            }
        }
        // FMSAND-6144: reopen sections in reverse fold priority while whole rows still fit so wide
        // phones and foldables never leave empty bands beneath folded drawers.
        for (candidate in FOLD_PRIORITY.asReversed()) {
            if (candidate in folded && usedRows(folded - candidate) <= availableRows) {
                folded.remove(candidate)
            }
        }
        return folded
    }

    private fun measuredRows(items: List<StarterItem>, columns: Int): Int {
        if (items.isEmpty()) return 0
        val placed = LauncherStarterSets.place(items, columns)
        return placed.maxOfOrNull { it.rowIndex + it.spanH } ?: 0
    }

    private fun sectionHeader(sectionKey: String, screenIndex: Int): StarterItem = StarterItem(
        kind = LauncherCellKind.SECTION,
        target = LauncherCellCommand.Section(sectionKey).encode(),
        spanW = LauncherSectionMembership.HEADER_SPAN_W,
        screenIndex = screenIndex,
    )
}
