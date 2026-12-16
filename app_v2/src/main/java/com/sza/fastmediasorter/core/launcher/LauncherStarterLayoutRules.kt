package com.sza.fastmediasorter.core.launcher

import com.sza.fastmediasorter.domain.model.launcher.LauncherCellCommand

/**
 * S2309: the screen class -> section order, per-section item budget and screen count.
 *
 * The rules live in one table rather than inside the composition conditions because the screen class is
 * a second axis multiplied into an already 800-line starter table (strategic §5.3, §7): expressed as
 * branching, nine screen classes times the groups they order is a branch count; expressed as a base rule
 * plus two adjustment tables it stays one order and six adjustments.
 *
 * **The profile is deliberately not an input here.** Strategic §5 splits the two axes: the profile
 * decides intent - which groups have anything in them at all - and the screen class decides capacity -
 * how much of that reaches the first screen, in what order, over how many screens. §5.3 asks for the
 * order rule to hold "без нового ветвления в каждом профиле". A per-profile order was written first and
 * measured wrong: it moved the app-functions and android-apps sections off screen 0 for the media and
 * glance profiles, which broke six behavioural assertions that had encoded those sections' position
 * since S0404. Content varies by profile because the groups it earns vary; layout does not.
 *
 * The unit of order is the group, never the section key: the starter table emits
 * [LauncherCellCommand.SECTION_WIDGETS] and [LauncherCellCommand.SECTION_RESOURCES] twice with different
 * content - the profile gadgets against the utility widgets, the resource shortcuts against the media
 * windows - so a list of keys could not say which of the two an entry means.
 */
object LauncherStarterLayoutRules {

    /**
     * The content groups the starter table builds, each naming the section key it seeds.
     *
     * Every key is read from [LauncherCellCommand]; this file declares no key string of its own, because
     * a second spelling of a section key is a section that silently stops matching its own header.
     *
     * [APP_FUNCTIONS] and [LAUNCHER_ACTIONS] share a key and are one section on screen. They stay two
     * groups because the emitted order is the order of this list and the launcher's own actions close the
     * section: the feature tiles are composed from the sub-program registry and the actions from the
     * action catalogue, so one group cannot produce both runs in that sequence. S3162 removed the budget
     * that used to be the other half of this reason.
     *
     * S2321: [CORE_RESOURCES] and [RESOURCES] are the same pairing for content. The aggregates are the
     * only entry point the desktop offers to a whole content type, so a budget that drops "All documents"
     * does not shorten a list, it removes documents from the launcher.
     */
    enum class StarterSectionGroup(val sectionKey: String) {
        PROFILE_GADGETS(LauncherCellCommand.SECTION_WIDGETS),

        /**
         * The closed set of content aggregates - recent, the four media types, the camera and "All
         * files". Unbounded for the same reason as [LAUNCHER_ACTIONS], and safely so: it cannot grow
         * without an edit to this file, unlike the open user tail in [RESOURCES].
         */
        CORE_RESOURCES(LauncherCellCommand.SECTION_RESOURCES),
        RESOURCES(LauncherCellCommand.SECTION_RESOURCES),
        APP_FUNCTIONS(LauncherCellCommand.SECTION_APP_FUNCTIONS),
        LAUNCHER_ACTIONS(LauncherCellCommand.SECTION_APP_FUNCTIONS),

        /**
         * S2735: the entries into the app's own settings - the third same-key pairing in this enum, for
         * the reason [LAUNCHER_ACTIONS] gives. A budget that shortened this group would not produce a
         * smaller settings section, it would produce a desktop with no way into the settings.
         */
        SETTINGS_ENTRIES(LauncherCellCommand.SECTION_SETTINGS),

        /** S2735: the quick entries into the Android system settings, which a budget may shorten. */
        SYSTEM_SETTINGS(LauncherCellCommand.SECTION_SETTINGS),
        ANDROID_APPS(LauncherCellCommand.SECTION_ANDROID_APPS),
        GOOGLE_APPS(LauncherCellCommand.SECTION_GOOGLE),
        UTILITY_WIDGETS(LauncherCellCommand.SECTION_WIDGETS),
        MEDIA_WINDOWS(LauncherCellCommand.SECTION_RESOURCES),
        STREAMS(LauncherCellCommand.SECTION_MAIN),
    }

    /**
     * @param sectionOrder the groups in the order they are emitted; a group absent from it seeds nothing.
     * @param itemBudget the maximum number of items a group seeds. A group with no entry is unbounded.
     * @param firstScreenSections how many leading entries of [sectionOrder] stay on screen index 0.
     * @param screenCount how many screens the composed desktop fills, in [MIN_SCREEN_COUNT]..[MAX_SCREEN_COUNT].
     */
    data class Rule(
        val sectionOrder: List<StarterSectionGroup>,
        val itemBudget: Map<StarterSectionGroup, Int>,
        val firstScreenSections: Int,
        val screenCount: Int,
    )

    const val MIN_SCREEN_COUNT = 1
    const val MAX_SCREEN_COUNT = 5

    private const val DEFAULT_SCREEN_COUNT = 2

    // Nine groups on screen 0 - through GOOGLE_APPS - which is the set the desktop carried before S2309
    // on the medium-wide class every adjustment below is stated relative to. S2321 raised it from six
    // with the CORE_RESOURCES split, S2735 raised it by the two entries of the settings section, and
    // FMSAND-5683 moved pinned shortcuts into the unsectioned top row.
    private const val DEFAULT_FIRST_SCREEN_SECTIONS = 9

    // Budgets of the base rule. Named because a bare number in a map literal says nothing about which
    // group it caps, and because detekt reads every one of them as a magic number.
    private const val BUDGET_GADGETS = 6
    private const val BUDGET_RESOURCES = 8

    // S2717: the owner's ceiling is 25 app cells on the roomiest grid. The size scaling below turns
    // this base into 11 compact / 18 medium / 25 expanded, so the number is stated once and the screen
    // class still decides how much of it a device gets.
    private const val BUDGET_ANDROID_APPS = 18

    // S2735: the leading entries of OsShortcutCatalog on a medium screen. The catalog is already ordered
    // by how often a phone user reaches for the target, so the cut is where the common ones end rather
    // than an arbitrary count - and the size scaling below shortens it to five on a compact screen.
    private const val BUDGET_SYSTEM_SETTINGS = 8
    private const val BUDGET_UTILITY_WIDGETS = 4
    private const val BUDGET_MEDIA_WINDOWS = 3
    private const val BUDGET_STREAMS = 2

    // Per-group floor, so a shrinking adjustment never empties a group it is only meant to shorten.
    private const val MIN_BUDGET = 1

    /**
     * How each size scales a base rule. A compact screen fits fewer full grid rows, so it both shortens
     * every group and moves a section off screen 0; an expanded one does the reverse (strategic §5).
     */
    private data class SizeAdjustment(
        val budgetPercent: Int,
        val firstScreenSectionsDelta: Int,
    )

    private const val COMPACT_BUDGET_PERCENT = 60
    private const val MEDIUM_BUDGET_PERCENT = 100
    private const val EXPANDED_BUDGET_PERCENT = 140
    private const val PERCENT_BASE = 100

    // FMSAND-5682 / FMSAND-5683: real-grid capacity scaling against a 6x9 (54-cell) reference screen.
    // First 7 groups cover Screen 0 (Widgets, Resources, App Functions, Settings); the remaining
    // 5 groups stay on Screen 1 with Utilities ordered ahead of App Grids.
    private const val FITTED_FIRST_SCREEN_SECTIONS = 7
    private const val REFERENCE_VISIBLE_CELLS = 54
    private const val MIN_GRID_CAPACITY_PERCENT = 50
    private const val MAX_GRID_CAPACITY_PERCENT = 150
    private const val MAX_ANDROID_APPS_BUDGET = 25

    private val SIZE_ADJUSTMENTS: Map<LauncherScreenClass.Size, SizeAdjustment> = mapOf(
        LauncherScreenClass.Size.COMPACT to SizeAdjustment(COMPACT_BUDGET_PERCENT, firstScreenSectionsDelta = -1),
        LauncherScreenClass.Size.MEDIUM to SizeAdjustment(MEDIUM_BUDGET_PERCENT, firstScreenSectionsDelta = 0),
        LauncherScreenClass.Size.EXPANDED to SizeAdjustment(EXPANDED_BUDGET_PERCENT, firstScreenSectionsDelta = 1),
    )

    /**
     * How each shape adjusts a base rule.
     *
     * An elongated screen loses one further section from screen 0 and pulls the utility widgets ahead of
     * the two app grids: a tall narrow screen shows few columns, so a row of small utility tiles costs a
     * fraction of what a row of an app grid costs to reach. A balanced shape gains a screen only on an
     * expanded size - that is where the grid is wide enough for the extra screen to hold whole sections
     * rather than the tail of one.
     */
    private data class ShapeAdjustment(
        val firstScreenSectionsDelta: Int,
        val screenCountDeltaWhenExpanded: Int,
        val utilitiesAheadOfAppGrids: Boolean,
    )

    private val SHAPE_ADJUSTMENTS: Map<LauncherScreenClass.Shape, ShapeAdjustment> = mapOf(
        LauncherScreenClass.Shape.BALANCED to ShapeAdjustment(
            firstScreenSectionsDelta = 0,
            screenCountDeltaWhenExpanded = 1,
            utilitiesAheadOfAppGrids = false,
        ),
        LauncherScreenClass.Shape.WIDE to ShapeAdjustment(
            firstScreenSectionsDelta = 0,
            screenCountDeltaWhenExpanded = 0,
            utilitiesAheadOfAppGrids = false,
        ),
        LauncherScreenClass.Shape.ELONGATED to ShapeAdjustment(
            firstScreenSectionsDelta = -1,
            screenCountDeltaWhenExpanded = 0,
            utilitiesAheadOfAppGrids = true,
        ),
    )

    /**
     * The rule for [screenClass].
     *
     * The medium-wide class returns the base rule unchanged, and the base rule is the layout the desktop
     * seeded before S2309 - so the class every existing behavioural test composes against still produces
     * exactly the desktop those tests were written for, and every other class is a stated departure from
     * it rather than an unmeasured redesign.
     */
    fun ruleFor(screenClass: LauncherScreenClass): Rule = adjust(baseRule(), screenClass)

    /**
     * FMSAND-5682: capacity rule computed from the real measured grid dimensions ([grid]) rather
     * than the three rough screen-size buckets. Unbounded groups stay unbounded, Screen 0 holds
     * Widgets, Resources, App Functions and Settings, and Screen 1 holds Utilities, Apps, Google,
     * Media Windows and Streams.
     */
    fun ruleFor(grid: LauncherMeasuredGrid): Rule {
        val base = baseRule()
        val sectionOrder = utilitiesAheadOfAppGrids(base.sectionOrder)
        val capacityPercent = (grid.visibleCells * PERCENT_BASE / REFERENCE_VISIBLE_CELLS)
            .coerceIn(MIN_GRID_CAPACITY_PERCENT, MAX_GRID_CAPACITY_PERCENT)
        val scaledBudget = base.itemBudget.mapValues { (group, budget) ->
            val scaled = scaleBudget(budget, capacityPercent)
            if (group == StarterSectionGroup.ANDROID_APPS) {
                scaled.coerceAtMost(MAX_ANDROID_APPS_BUDGET)
            } else {
                scaled
            }
        }
        return base.copy(
            sectionOrder = sectionOrder,
            itemBudget = scaledBudget,
            firstScreenSections = keepSameKeyGroupsTogether(sectionOrder, FITTED_FIRST_SCREEN_SECTIONS),
            screenCount = DEFAULT_SCREEN_COUNT,
        )
    }

    private fun adjust(base: Rule, screenClass: LauncherScreenClass): Rule {
        val size = SIZE_ADJUSTMENTS.getValue(screenClass.size)
        val shape = SHAPE_ADJUSTMENTS.getValue(screenClass.shape)
        val screenCountDelta = if (screenClass.size == LauncherScreenClass.Size.EXPANDED) {
            shape.screenCountDeltaWhenExpanded
        } else {
            0
        }
        val sectionOrder = if (shape.utilitiesAheadOfAppGrids) {
            utilitiesAheadOfAppGrids(base.sectionOrder)
        } else {
            base.sectionOrder
        }
        val cut = (base.firstScreenSections + size.firstScreenSectionsDelta + shape.firstScreenSectionsDelta)
            .coerceIn(1, sectionOrder.size)
        return base.copy(
            sectionOrder = sectionOrder,
            itemBudget = base.itemBudget.mapValues { (_, budget) -> scaleBudget(budget, size.budgetPercent) },
            firstScreenSections = keepSameKeyGroupsTogether(sectionOrder, cut),
            screenCount = (base.screenCount + screenCountDelta).coerceIn(MIN_SCREEN_COUNT, MAX_SCREEN_COUNT),
        )
    }

    /**
     * Moves [StarterSectionGroup.UTILITY_WIDGETS] directly ahead of [StarterSectionGroup.ANDROID_APPS],
     * leaving every other entry where it was.
     *
     * Stated as a move rather than as a second literal order so the two orders cannot drift apart when a
     * group is added to one of them: there is one list in this file, and the shapes that depart from it
     * say how, not what.
     */
    private fun utilitiesAheadOfAppGrids(order: List<StarterSectionGroup>): List<StarterSectionGroup> {
        val rest = order.filterNot { it == StarterSectionGroup.UTILITY_WIDGETS }
        val at = rest.indexOf(StarterSectionGroup.ANDROID_APPS)
        if (at < 0) {
            return order
        }
        return rest.subList(0, at) + StarterSectionGroup.UTILITY_WIDGETS + rest.subList(at, rest.size)
    }

    /**
     * Pushes the screen cut past any group that shares the section key of the group before it.
     *
     * Splitting such a pair across screens would put one section key on two screens, and a section is
     * addressed by its key alone - the two halves would fold as one and collide in the packing map. The
     * current adjustments cannot reach either pair's cut, so this is a guard rather than a live branch;
     * it exists because the alternative is an invariant that only holds while nobody edits the numbers
     * above.
     *
     * S2321 generalised it from the single [StarterSectionGroup.LAUNCHER_ACTIONS] test: the split of the
     * resources into a core group and a user tail created a second same-key pair, and a guard naming one
     * pair by hand is a guard that stops covering the file the next time a group is added.
     */
    private fun keepSameKeyGroupsTogether(order: List<StarterSectionGroup>, cut: Int): Int {
        var at = cut
        while (at in 1 until order.size && order[at].sectionKey == order[at - 1].sectionKey) {
            at++
        }
        return at
    }

    private fun scaleBudget(budget: Int, percent: Int): Int =
        (budget * percent / PERCENT_BASE).coerceAtLeast(MIN_BUDGET)

    /**
     * The base rule, stated for the medium-wide screen class the adjustments are relative to.
     *
     * The order is the one a desktop seeded before S2309: the device's own gadgets and resources lead,
     * the launcher's service groups follow, and the second-screen widget groups trail. Keeping it
     * identical is what makes this ticket a change of capacity rather than a silent redesign of what a
     * fresh desktop contains.
     */
    private fun baseRule() = Rule(
        sectionOrder = listOf(
            StarterSectionGroup.PROFILE_GADGETS,
            StarterSectionGroup.CORE_RESOURCES,
            StarterSectionGroup.RESOURCES,
            StarterSectionGroup.APP_FUNCTIONS,
            StarterSectionGroup.LAUNCHER_ACTIONS,
            StarterSectionGroup.SETTINGS_ENTRIES,
            StarterSectionGroup.SYSTEM_SETTINGS,
            StarterSectionGroup.ANDROID_APPS,
            StarterSectionGroup.GOOGLE_APPS,
            StarterSectionGroup.UTILITY_WIDGETS,
            StarterSectionGroup.MEDIA_WINDOWS,
            StarterSectionGroup.STREAMS,
        ),
        itemBudget = defaultBudget(),
        firstScreenSections = DEFAULT_FIRST_SCREEN_SECTIONS,
        screenCount = DEFAULT_SCREEN_COUNT,
    )

    /**
     * [StarterSectionGroup.LAUNCHER_ACTIONS] deliberately has no entry: it is unbounded. Every item in it
     * is a way out of the launcher or into its settings, and a subset of those is not a smaller version
     * of the group, it is a desktop missing an exit.
     *
     * S2321: [StarterSectionGroup.CORE_RESOURCES] is unbounded for the same reason. Under the single
     * budgeted resources group it had, the compact scale of [BUDGET_RESOURCES] cut the list at four and
     * dropped "All documents", the camera and "All files" off every phone.
     *
     * S2735: [StarterSectionGroup.SETTINGS_ENTRIES] joins them. The section's whole purpose is to be
     * where the settings are found, and a compact screen is not a reason to seed it without them.
     *
     * S3162: [StarterSectionGroup.APP_FUNCTIONS] and [StarterSectionGroup.GOOGLE_APPS] join them last,
     * because each is a closed catalogue - the launcher-shortcut surface of the sub-program registry and
     * `LauncherStarterSets.GOOGLE_APP_PACKAGES` - and its size is therefore already bounded by its
     * source. A budget on such a group does not shorten an open list, it deletes a cell: nothing else
     * seeds the sub-programs the cut drops, and the Android-apps section subtracts the whole installed
     * Google catalogue rather than the part a budget admitted, so a cut Google app left the desktop
     * altogether. Both numbers had silently stopped covering their catalogue as it grew.
     */
    private fun defaultBudget(): Map<StarterSectionGroup, Int> = mapOf(
        StarterSectionGroup.PROFILE_GADGETS to BUDGET_GADGETS,
        StarterSectionGroup.RESOURCES to BUDGET_RESOURCES,
        StarterSectionGroup.SYSTEM_SETTINGS to BUDGET_SYSTEM_SETTINGS,
        StarterSectionGroup.ANDROID_APPS to BUDGET_ANDROID_APPS,
        StarterSectionGroup.UTILITY_WIDGETS to BUDGET_UTILITY_WIDGETS,
        StarterSectionGroup.MEDIA_WINDOWS to BUDGET_MEDIA_WINDOWS,
        StarterSectionGroup.STREAMS to BUDGET_STREAMS,
    )
}
