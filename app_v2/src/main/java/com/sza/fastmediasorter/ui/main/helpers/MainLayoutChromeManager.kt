package com.sza.fastmediasorter.ui.main.helpers

import android.content.res.Configuration
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.Space
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.view.doOnLayout
import androidx.core.view.isVisible
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.orientation.isShortLandscape
import com.sza.fastmediasorter.core.orientation.isWideLayout
import com.sza.fastmediasorter.databinding.ActivityMainBinding
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.model.MediaType
import com.sza.fastmediasorter.domain.model.ResourceGridCellSize
import com.sza.fastmediasorter.ui.common.MediaTypeColorCatalog
import com.sza.fastmediasorter.ui.main.FilterResourceDialog
import com.sza.fastmediasorter.ui.main.MainState
import com.sza.fastmediasorter.ui.main.ResourceAdapter
import timber.log.Timber

/**
 * Owns the cross-cutting layout chrome for MainActivity: orientation-aware toolbar labels,
 * width-aware RecyclerView layout manager, compact toolbar sizing, and grid item spacing.
 *
 * Extracted from MainActivity to keep the activity below the 1000-line cap.
 */
class MainLayoutChromeManager(
    private val activity: AppCompatActivity,
    private val binding: ActivityMainBinding,
    private val isResourceGridMode: () -> Boolean,
    // S1285: supplied rather than injected so the helper keeps taking no repository - it reads the
    // current step at the moment it recomputes the span, the same way it reads the grid mode.
    private val resourceGridCellSize: () -> ResourceGridCellSize = { ResourceGridCellSize.DEFAULT },
    private val onControlBarFreeWidth: (Int) -> Unit = {},
    private val onOverflowChanged: () -> Unit = {},
    // The table pane is inflated from a stub its own manager binds, so this activity binding has no field for it.
    private val resourceTableFocusBand: () -> Pair<View, View>? = { null }
) {

    private var gridSpacingDecoration: RecyclerView.ItemDecoration? = null
    private var appliedGridSpacingPx: Int? = null
    private var compactElementsEnabled = false

    // S5331: kept apart from the effective value so a rotation back to portrait restores what the user chose.
    private var userCompactElements = false
    private var shortLandscape = false

    // S4792: starts at the adapter's own default (inline); the settings collector overwrites it on the first
    // emission, so a fresh install in overflow mode rebuilds the span once.
    private var resourceOpsInOverflow = false

    /** Command ids the last plan pushed off the bar and into the "⋮" menu. */
    private var overflowedIds: Set<Int> = emptySet()

    /** Commands a feature toggle has switched off; never candidates, never shown. */
    private val ineligibleCommandIds = mutableSetOf<Int>()

    fun isOverflowed(viewId: Int): Boolean = viewId in overflowedIds

    fun hasOverflow(): Boolean = overflowedIds.isNotEmpty()

    /** Command id to label resource, in bar order - the "⋮" menu builds its entries from this list. */
    val commandLabels: List<Pair<Int, Int>>
        get() = commandCells.map { (button, labelRes) -> button.id to labelRes }

    /**
     * S1672: report whether a command is switched on at all (Favorites has a settings toggle).
     * Eligibility is held here rather than read back from view visibility, because this class's own
     * eviction writes the same GONE and would otherwise be mistaken for a feature gate - the Browse
     * bar learned that in S0374. Recomputes only when the answer actually changes.
     */
    fun setCommandEligible(viewId: Int, eligible: Boolean) {
        val changed = if (eligible) {
            ineligibleCommandIds.remove(viewId)
        } else {
            ineligibleCommandIds.add(viewId)
        }
        if (changed) applyControlBarOverflow()
    }

    /**
     * Show or hide text labels on toolbar buttons depending on orientation, and re-apply the rest of
     * the landscape control-bar delta.
     *
     * S1549: MainActivity declares android:configChanges, so layout-land/activity_main.xml is
     * inflated on a landscape cold start but never on a rotation. Labels alone left the button
     * metrics, the row gravity and the seven-cell separator pattern frozen at the first inflation.
     */
    fun updateToolbarButtonLabels(config: Configuration) {
        val isWide = config.isWideLayout()
        Timber.d("updateToolbarButtonLabels: isWide=$isWide")
        shortLandscape = config.isShortLandscape()
        applyCommandBarMetrics(isWide)
        applyToolbarSizing()
        applyLabels(isWide)
        applyControlBarOverflow()
    }

    /**
     * Values come from qualified dimens, so the resource bucket - not this code - decides which
     * variant they belong to. The style itself is never swapped: a View reads it once at inflation.
     */
    private fun applyCommandBarMetrics(isWide: Boolean) {
        styleCommandButton(
            button = binding.btnExit,
            minWidthRes = R.dimen.main_cmd_first_min_width,
            paddingStartRes = R.dimen.main_cmd_first_padding_start,
            paddingEndRes = R.dimen.main_cmd_first_padding_end,
            iconPaddingRes = R.dimen.main_cmd_first_icon_padding,
            iconGravity = if (isWide) {
                MaterialButton.ICON_GRAVITY_TEXT_START
            } else {
                MaterialButton.ICON_GRAVITY_START
            }
        )
        styleCommandButton(
            button = binding.btnMainDropdownMenu,
            minWidthRes = R.dimen.main_cmd_menu_min_width,
            paddingStartRes = R.dimen.main_cmd_menu_padding_start,
            paddingEndRes = R.dimen.main_cmd_menu_padding_end,
            iconPaddingRes = R.dimen.main_cmd_icon_padding,
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
        )
        // Use the apps grid icon in all widths so Programs matches sibling command icons;
        // applyLabels() toggles its text together with the other toolbar commands.
        binding.btnMainDropdownMenu.setIconResource(R.drawable.ic_apps)
        binding.btnMainDropdownMenu.contentDescription = activity.getString(R.string.programs)
        listOf(
            binding.btnAddResource,
            binding.btnFilter,
            binding.btnUnifiedSearch,
            binding.btnRefresh,
            binding.btnSettings,
            binding.btnToggleView,
            binding.btnFavorites,
            binding.btnHelp,
            binding.btnStartPlayer
        ).forEach { button ->
            styleCommandButton(
                button = button,
                minWidthRes = R.dimen.main_cmd_min_width,
                paddingStartRes = R.dimen.main_cmd_padding_start,
                paddingEndRes = R.dimen.main_cmd_padding_end,
                iconPaddingRes = R.dimen.main_cmd_icon_padding
            )
        }
        binding.layoutControlButtons.gravity =
            if (activity.resources.getBoolean(R.bool.main_cmd_bar_center_vertical)) {
                Gravity.CENTER_VERTICAL
            } else {
                Gravity.TOP or Gravity.START
            }
        syncControlBarSeparators()
    }

    /**
     * Portrait Exit uses ICON_GRAVITY_START so the icon sits flush at x=0 inside its 60dp leading
     * cell (matching the programs and streams panels); ICON_GRAVITY_TEXT_START centers an empty-label
     * button inside minWidth, shifting Exit right. Wide mode uses ICON_GRAVITY_TEXT_START with labels.
     */
    private fun styleCommandButton(
        button: MaterialButton,
        minWidthRes: Int,
        paddingStartRes: Int,
        paddingEndRes: Int,
        iconPaddingRes: Int,
        iconGravity: Int = MaterialButton.ICON_GRAVITY_TEXT_START
    ) {
        val res = activity.resources
        button.minWidth = res.getDimensionPixelSize(minWidthRes)
        button.setPaddingRelative(
            res.getDimensionPixelSize(paddingStartRes),
            button.paddingTop,
            res.getDimensionPixelSize(paddingEndRes),
            button.paddingBottom
        )
        button.iconPadding = res.getDimensionPixelSize(iconPaddingRes)
        button.iconGravity = iconGravity
        button.setTextSize(TypedValue.COMPLEX_UNIT_PX, res.getDimension(R.dimen.main_cmd_text_size))
        AppCompatResources.getColorStateList(activity, R.color.command_button_text)
            ?.let(button::setTextColor)
    }

    /**
     * The wide bar separates its commands with narrow Space cells that exist in no other variant, so
     * this is the one part of the delta that has to create views rather than write attributes.
     *
     * Idempotent by construction: every cell this method creates carries [SEPARATOR_TAG], and the
     * sync removes all tagged children before inserting the current set. A second rotation therefore
     * replaces the row's separators instead of stacking another five, and the tag - rather than a
     * field - is what remembers them, so the guarantee survives this manager being rebuilt over a
     * view tree that already has them.
     */
    private fun syncControlBarSeparators() {
        val bar = binding.layoutControlButtons
        for (i in bar.childCount - 1 downTo 0) {
            if (bar.getChildAt(i).tag == SEPARATOR_TAG) {
                bar.removeViewAt(i)
            }
        }
        val width = activity.resources.getDimensionPixelSize(R.dimen.main_cmd_bar_separator_width)
        if (width <= 0) {
            return
        }
        separatorAnchors.forEach { anchor ->
            val index = bar.indexOfChild(anchor)
            if (index >= 0) {
                bar.addView(newSeparator(width), index + 1)
            }
        }
    }

    /** Each command the wide bar follows with a separator; the menu wrapper carries its own. */
    private val separatorAnchors: List<View>
        get() = listOf(
            binding.btnAddResource,
            binding.btnFilter,
            binding.btnUnifiedSearch,
            binding.btnRefresh,
            binding.btnSettings,
            binding.btnToggleView
        )

    private fun newSeparator(width: Int): Space = Space(activity).apply {
        tag = SEPARATOR_TAG
        layoutParams = LinearLayout.LayoutParams(width, LinearLayout.LayoutParams.MATCH_PARENT)
    }

    /**
     * S0972 / S1672: the control bar is a non-wrapping horizontal row, so a button that does not fit
     * is simply clipped by the parent. The fit is measured rather than bucketed by width, because the
     * visible-button count varies (Menu/Toggle can be GONE) and the wide layout turns every label on
     * at once, which is the widest the row ever gets.
     *
     * S1672 replaced the 2026-07-06 rule of sacrificing one named button: labels come off the whole
     * row first, and only if icon-only still does not fit are commands evicted from the right edge,
     * as many as the shortfall requires. Every evicted command stays reachable in the "⋮" menu, whose
     * anchor is therefore reserved out of the budget instead of competing for it.
     *
     * S1443: collapsed-panel chips are passengers, not commands, so they are not candidates and never
     * enter the fit sum; the width left over is reported through [onControlBarFreeWidth], and a bar
     * that evicted anything reports zero, so no chip moves in while a command is being cut.
     */
    fun applyControlBarOverflow() {
        val bar = binding.layoutControlButtons
        bar.doOnLayout {
            // S1549: the separators are children of the row but never candidates, so their width has
            // to leave the budget - otherwise the planner fits a row wider than the one it measured
            // and the last label is clipped again, the very failure S1672 removed.
            val available = bar.width - bar.paddingStart - bar.paddingEnd - separatorsWidth(bar)
            if (available > 0) applyControlBarPlan(bar, available)
        }
    }

    private fun separatorsWidth(bar: ViewGroup): Int {
        var total = 0
        for (i in 0 until bar.childCount) {
            val child = bar.getChildAt(i)
            if (child.tag == SEPARATOR_TAG) {
                total += child.layoutParams.width
            }
        }
        return total
    }

    private fun applyControlBarPlan(bar: ViewGroup, availableWidthPx: Int) {
        val cells = commandCells.filterNot { (button, _) -> button.id in ineligibleCommandIds }
        // Reset first so the fit decision is made against the full eligible set, not a prior eviction.
        commandCells.forEach { (button, _) ->
            button.visibility = if (button.id in ineligibleCommandIds) View.GONE else View.VISIBLE
        }
        val labelsPreferred = activity.resources.configuration.isWideLayout()
        val candidates = measureCandidates(bar, cells, labelsPreferred)
        // Measure btnMainDropdownMenu directly so its width is reserved even when GONE inside its
        // LinearLayout wrapper; otherwise an eviction summons the button onto an already-full bar.
        val tableReservePx = tableSearchReservePx()
        val labelledReservePx = measureMenuAnchorWidthPx(bar, labelsPreferred) + tableReservePx
        val iconOnlyReservePx = if (labelsPreferred) {
            measureMenuAnchorWidthPx(bar, labelled = false) + tableReservePx
        } else {
            labelledReservePx
        }
        val plan = MainCommandBarPlanner.plan(
            availableWidthPx = availableWidthPx,
            reservedWidthPx = labelledReservePx,
            labelsPreferred = labelsPreferred,
            candidates = candidates,
            reservedIconOnlyWidthPx = iconOnlyReservePx
        )
        applyLabels(plan.labelsVisible)
        cells.forEach { (button, _) ->
            button.visibility = if (button.id in plan.visibleIds) View.VISIBLE else View.GONE
        }
        val appliedReservePx = if (plan.labelsVisible) labelledReservePx else iconOnlyReservePx
        reportFreeWidth(availableWidthPx - appliedReservePx, candidates, plan)
        publishOverflow(plan)
        healProbeMeasurements(bar)
        restitchControlBarFocusChain()
    }

    private fun measureMenuAnchorWidthPx(bar: ViewGroup, labelled: Boolean): Int {
        val button = binding.btnMainDropdownMenu
        val wrapper = binding.layoutMainDropdownMenu
        button.text = if (labelled) activity.getString(R.string.programs) else ""
        var childrenWidth = measuredWidthOf(button, bar)
        for (i in 0 until wrapper.childCount) {
            val child = wrapper.getChildAt(i)
            if (child !== button && child.visibility != View.GONE) {
                childrenWidth += measuredWidthOf(child, bar)
            }
        }
        val wrapperLp = wrapper.layoutParams as? ViewGroup.MarginLayoutParams
        return childrenWidth + wrapper.paddingStart + wrapper.paddingEnd +
            (wrapperLp?.marginStart ?: 0) + (wrapperLp?.marginEnd ?: 0)
    }

    /**
     * S4041: the table's search field takes the bar's spare width through its weight, so only its minimum
     * is reserved - enough to type into, and never so much that a command is pushed into the menu by it.
     */
    private fun tableSearchReservePx(): Int {
        val search = binding.layoutResourceTableSearch
        if (search.visibility != View.VISIBLE) return 0
        val lp = search.layoutParams as? ViewGroup.MarginLayoutParams
        return activity.resources.getDimensionPixelSize(R.dimen.resource_table_search_min_width) +
            (lp?.marginStart ?: 0) + (lp?.marginEnd ?: 0)
    }

    /** The evictable commands in bar order; the "⋮" wrapper between Refresh and Settings is the anchor. */
    private val commandCells: List<Pair<MaterialButton, Int>> by lazy {
        listOf(
            binding.btnExit to R.string.exit,
            binding.btnAddResource to R.string.add,
            binding.btnFilter to R.string.search,
            binding.btnUnifiedSearch to R.string.unified_search_title,
            binding.btnRefresh to R.string.refresh,
            binding.btnSettings to R.string.settings,
            binding.btnToggleView to R.string.toggle_view,
            binding.btnFavorites to R.string.favorites,
            binding.btnHelp to R.string.help,
            binding.btnStartPlayer to R.string.slideshow
        )
    }

    private fun applyLabels(visible: Boolean) {
        commandCells.forEach { (button, labelRes) ->
            button.text = if (visible) activity.getString(labelRes) else null
        }
        binding.btnMainDropdownMenu.text = if (visible) activity.getString(R.string.programs) else ""
    }

    /**
     * Both label modes are measured in one pass: the planner cannot choose the icon-only rollback
     * without knowing what the row costs without its labels.
     */
    private fun measureCandidates(
        bar: ViewGroup,
        cells: List<Pair<MaterialButton, Int>>,
        labelsPreferred: Boolean
    ): List<CommandCandidate> {
        applyLabels(labelsPreferred)
        val labelled = cells.map { (button, _) -> measuredWidthOf(button, bar) }
        val iconOnly = if (labelsPreferred) {
            applyLabels(false)
            cells.map { (button, _) -> measuredWidthOf(button, bar) }
        } else {
            labelled
        }
        return cells.mapIndexed { index, (button, _) ->
            CommandCandidate(button.id, labelled[index], iconOnly[index])
        }
    }

    private fun measuredWidthOf(view: View, bar: ViewGroup): Int {
        view.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(bar.height, View.MeasureSpec.AT_MOST)
        )
        val lp = view.layoutParams as? ViewGroup.MarginLayoutParams
        return view.measuredWidth + (lp?.marginStart ?: 0) + (lp?.marginEnd ?: 0)
    }

    private fun reportFreeWidth(
        budgetPx: Int,
        candidates: List<CommandCandidate>,
        plan: CommandBarPlan
    ) {
        val consumed = candidates.filter { it.viewId in plan.visibleIds }
            .sumOf { if (plan.labelsVisible) it.labelledWidthPx else it.iconOnlyWidthPx }
        onControlBarFreeWidth(if (plan.overflowIds.isEmpty()) budgetPx - consumed else 0)
    }

    private fun publishOverflow(plan: CommandBarPlan) {
        val next = plan.overflowIds.toSet()
        if (next != overflowedIds) {
            overflowedIds = next
            onOverflowChanged()
        }
    }

    /**
     * S1258: the probe measure() above overwrites each child's measured size with its preferred one.
     * TextView centers TEXT against getMeasuredHeight() while compound-drawable ICONS center against
     * the real height, so a stale probe leaves labels riding (height-measuredHeight)/2 px high (4px
     * at 48dp, 8px at 56dp buttons). Heal via post: this block can run inside a layout pass
     * (doOnLayout), where an inline requestLayout gets superseded by later re-probes; a posted
     * forceLayout+requestLayout runs after the frame settles and the follow-up pass re-measures with
     * true specs (proven on-device: measuredHeight 40->56). S1672 measures twice, which doubles the
     * exposure this heal covers.
     */
    private fun healProbeMeasurements(bar: ViewGroup) {
        bar.post {
            for (i in 0 until bar.childCount) {
                bar.getChildAt(i).forceLayout()
            }
            bar.requestLayout()
        }
    }

    /** Picks LinearLayoutManager / GridLayoutManager + spanCount based on screen width and grid mode. */
    fun updateLayoutManagerForScreenSize() {
        val gridMode = isResourceGridMode()
        val res = activity.resources
        val isWideScreen = res.configuration.isWideLayout()

        Timber.d("updateLayoutManagerForScreenSize: isWideScreen=$isWideScreen, isGridMode=$gridMode")

        if (gridMode) {
            // Compact Grid Mode - use resource-based column counts
            val baseSpan = if (isWideScreen) {
                res.getInteger(R.integer.grid_column_count_landscape)
            } else {
                res.getInteger(R.integer.grid_column_count)
            }
            // S1285: the user's step scales the count the configuration already picked, so every width
            // and orientation qualifier keeps working; MEDIUM is the identity and changes nothing.
            val spanCount = resourceGridCellSize().spanFor(baseSpan)
            val current = binding.rvResources.layoutManager
            if (current !is GridLayoutManager || current.spanCount != spanCount) {
                binding.rvResources.layoutManager = GridLayoutManager(activity, spanCount)
            }
        } else if (isWideScreen) {
            // Wide screen (tablet or rotated phone): cap columns by available width so split-screen
            // windows with landscape aspect ratio fall back to a 1-column list instead of crushing cards.
            val columnCount = resourceListColumnCap(res.getInteger(R.integer.resource_grid_column_count))
            val current = binding.rvResources.layoutManager
            if (columnCount <= 1) {
                if (current !is LinearLayoutManager || current is GridLayoutManager) {
                    binding.rvResources.layoutManager = LinearLayoutManager(activity)
                }
            } else if (current !is GridLayoutManager || current.spanCount != columnCount) {
                binding.rvResources.layoutManager = GridLayoutManager(activity, columnCount)
            }
        } else {
            // Phone portrait: list
            if (binding.rvResources.layoutManager !is LinearLayoutManager ||
                binding.rvResources.layoutManager is GridLayoutManager
            ) {
                binding.rvResources.layoutManager = LinearLayoutManager(activity)
            }
        }
        refreshGridSpacing()
    }

    /**
     * S4792: inline action buttons widen every row, so flipping "operations in the overflow menu" changes how
     * many columns fit; the span is rebuilt only when the value actually changed, to keep the scroll position.
     */
    fun setResourceOpsInOverflow(inOverflow: Boolean) {
        if (resourceOpsInOverflow == inOverflow) return
        resourceOpsInOverflow = inOverflow
        updateLayoutManagerForScreenSize()
    }

    /**
     * Caps the configured column count so each resource card keeps a readable width, both with
     * inline action buttons (S4792) and in overflow mode (narrow split-screen windows). The window
     * width in dp is read from the configuration, not from the RecyclerView, because this runs
     * before the first layout pass and on a rotation the view still reports the old width.
     */
    private fun resourceListColumnCap(configured: Int): Int {
        val res = activity.resources
        val minCellWidthRes = if (!resourceOpsInOverflow && res.getBoolean(R.bool.is_resource_actions_inline)) {
            R.dimen.resource_row_inline_min_cell_width
        } else {
            R.dimen.resource_row_min_cell_width
        }
        val windowWidthPx = res.configuration.screenWidthDp * res.displayMetrics.density
        val fittingColumns = (windowWidthPx / res.getDimension(minCellWidthRes)).toInt()
        return fittingColumns.coerceIn(1, configured)
    }

    /** Stores the user's compact preference; a short landscape window is compact whatever it says (S5331). */
    fun applyCompactToolbar(compact: Boolean) {
        userCompactElements = compact
        applyToolbarSizing()
        applyControlBarOverflow()
    }

    /** Compact mode: zero vertical padding + reduced button height. Normal mode: dimen-based values. */
    private fun applyToolbarSizing() {
        val compact = userCompactElements || shortLandscape
        compactElementsEnabled = compact
        val res = activity.resources
        val barPad = if (compact) 0 else res.getDimensionPixelSize(R.dimen.control_bar_padding)
        val btnH = res.getDimensionPixelSize(
            if (compact) R.dimen.control_button_size_compact else R.dimen.control_button_size
        )
        // S1672: horizontal padding carries the system-bar insets (see applyEdgeToEdgeInsets), so
        // compact mode changes the vertical padding only and must not zero the sides.
        val bar = binding.layoutControlButtons
        bar.setPadding(bar.paddingLeft, barPad, bar.paddingRight, barPad)
        for (i in 0 until binding.layoutControlButtons.childCount) {
            val child = binding.layoutControlButtons.getChildAt(i)
            val lp = child.layoutParams
            if (lp.height > 0) {
                lp.height = btnH
                child.layoutParams = lp
            }
        }
        // S1263: the Programs button sits inside the layoutMainDropdownMenu wrapper, so the
        // direct-children loop above never resizes it - in compact mode it stayed at the full
        // height inside a shorter row and its centered content sank below the row centre.
        binding.btnMainDropdownMenu.layoutParams?.let { lp ->
            if (lp.height > 0) {
                lp.height = btnH
                binding.btnMainDropdownMenu.layoutParams = lp
            }
        }
        binding.layoutControlButtons.requestLayout()
    }

    /** Apply or remove inter-item spacing decoration for the resource grid. */
    fun refreshGridSpacing() {
        // RecyclerView refuses decoration changes during a layout or scroll pass.
        if (binding.rvResources.isComputingLayout) {
            binding.rvResources.post { refreshGridSpacing() }
            return
        }
        val spacingPx = if (binding.rvResources.layoutManager is GridLayoutManager) {
            ((if (compactElementsEnabled) 2 else 4) * activity.resources.displayMetrics.density).toInt()
        } else {
            null
        }
        // Runs on every state emission, so an unchanged spacing must not invalidate the list again.
        if (spacingPx == appliedGridSpacingPx) return
        appliedGridSpacingPx = spacingPx
        gridSpacingDecoration?.let { binding.rvResources.removeItemDecoration(it) }
        gridSpacingDecoration = null
        if (spacingPx != null) {
            val dec = object : RecyclerView.ItemDecoration() {
                override fun getItemOffsets(
                    outRect: android.graphics.Rect,
                    view: View,
                    parent: RecyclerView,
                    state: RecyclerView.State
                ) {
                    outRect.set(spacingPx, spacingPx, spacingPx, spacingPx)
                }
            }
            gridSpacingDecoration = dec
            binding.rvResources.addItemDecoration(dec)
        }
    }

    /**
     * S0289: rebuild the horizontal focus chain across only the currently-visible control-bar buttons.
     * Skipped (GONE) buttons drop out of nextFocusLeft/nextFocusRight so the chain stays contiguous.
     */
    fun restitchControlBarFocusChain() {
        // S1443: the button list stays hard-coded rather than walked from the bar's children -
        // btnMainDropdownMenu sits inside the layoutMainDropdownMenu wrapper (S1263), so a
        // direct-children walk would put the wrapper in the chain and drop that button out of it.
        val buttons: List<View> = listOf(
            binding.btnExit,
            binding.btnAddResource,
            binding.btnFilter,
            binding.btnUnifiedSearch,
            binding.btnRefresh,
            binding.btnMainDropdownMenu,
            binding.btnSettings,
            binding.btnToggleView,
            binding.btnFavorites,
            binding.btnHelp,
            binding.btnStartPlayer
        )
        val inlineChips: List<View> = listOf(
            binding.chipProgramsCollapsed,
            binding.chipStreamsCollapsed,
            binding.chipFilterCollapsed
        ).filter { it.parent === binding.layoutControlButtons }
            .sortedBy { binding.layoutControlButtons.indexOfChild(it) }
        // S4041: the search field ends the chain while the table shows; its wrapper decides visibility.
        val search = listOfNotNull(
            binding.etResourceTableSearch.takeIf { binding.layoutResourceTableSearch.visibility == View.VISIBLE }
        )
        val candidates = (buttons + inlineChips).filter { it.visibility == View.VISIBLE } + search
        if (candidates.isEmpty()) return
        candidates.forEachIndexed { i, view ->
            val prev = if (i > 0) candidates[i - 1].id else View.NO_ID
            val next = if (i < candidates.lastIndex) candidates[i + 1].id else View.NO_ID
            view.nextFocusLeftId = prev
            view.nextFocusRightId = next
            // Vertical moves are resolved live across visible bands so intermediate panels are never skipped.
            view.nextFocusDownId = View.NO_ID
        }
    }

    /**
     * Move D-pad focus one visible vertical band up or down across main-screen chrome
     * (toolbar, collapsed chips, programs, streams, resource tabs, recording indicator,
     * first-run Add folder card, content area, stream mini control).
     */
    fun moveVerticalBandFocus(currentFocus: View?, direction: Int): Boolean {
        val target = currentFocus?.let { focused ->
            val bands = visibleVerticalBands(binding, resourceTableFocusBand())
            val currentIndex = bands.indexOfFirst { (container, _) -> isDescendantOrSelf(focused, container) }
            val nextIndex = when (direction) {
                View.FOCUS_DOWN -> currentIndex + 1
                View.FOCUS_UP -> currentIndex - 1
                else -> -1
            }
            if (currentIndex >= 0 && nextIndex in bands.indices) bands[nextIndex].second() else null
        }
        return target?.requestFocus() == true
    }

    /** Move D-pad focus from the top row of the resource list to the nearest visible band above it. */
    fun focusBandAboveResources(): Boolean = moveVerticalBandFocus(binding.rvResources, View.FOCUS_UP)

    /** Move D-pad focus from the bottom row of the resource list to the nearest visible band below it. */
    fun focusBandBelowResources(): Boolean = moveVerticalBandFocus(binding.rvResources, View.FOCUS_DOWN)

    /**
     * RecyclerView bottom inset so the list ends at the top of the nav bar. The list is clipped to that
     * padding: with a transparent bar, an unclipped list draws cards under the bar's buttons and under
     * the debug version label, which the safe-bounds rule (Rule 17) rules out for the Main screen.
     * Runs inside setupViews' post{}, so it re-requests insets after the initial dispatch was already missed.
     */
    fun applyEdgeToEdgeInsets() {
        // S1672: the app draws edge to edge, so the bar's own width runs under the landscape
        // navigation bar - the row then measures as fitting while its last label sits behind the
        // system strip. Padding the bar by the horizontal bars + cutout insets is what makes
        // "available width" mean usable width, and the planner is re-run because that budget changed.
        // The inset is added to the declared padding: replacing it glued the first button to the screen edge.
        val barBaseLeft = binding.layoutControlButtons.paddingLeft
        val barBaseRight = binding.layoutControlButtons.paddingRight
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(binding.layoutControlButtons) { view, insets ->
            val safe = insets.getInsets(
                androidx.core.view.WindowInsetsCompat.Type.systemBars() or
                    androidx.core.view.WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(barBaseLeft + safe.left, view.paddingTop, barBaseRight + safe.right, view.paddingBottom)
            applyControlBarOverflow()
            insets
        }
        androidx.core.view.ViewCompat.requestApplyInsets(binding.layoutControlButtons)

        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(binding.rvResources) { view, insets ->
            val navBar = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.navigationBars())
            // In landscape the bottom inset is 0, so the debug version label needs its own strip.
            val strip = maxOf(navBar.bottom, VersionOverlayManager.reservedBottomPx(view.context))
            val coveredBelow = binding.layoutMediaTypeLegend.isVisible || binding.tvFilterWarning.isVisible
            val bottom = if (coveredBelow) 0 else strip
            view.setPadding(view.paddingLeft, view.paddingTop, view.paddingRight, bottom)
            (view as? android.view.ViewGroup)?.clipToPadding = true
            insets
        }
        androidx.core.view.ViewCompat.requestApplyInsets(binding.rvResources)

        val legendBaseBottom = binding.layoutMediaTypeLegend.paddingBottom
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(binding.layoutMediaTypeLegend) { view, insets ->
            val navBar = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.navigationBars())
            view.setPadding(
                view.paddingLeft,
                view.paddingTop,
                view.paddingRight,
                legendBaseBottom + if (binding.tvFilterWarning.isVisible) 0 else navBar.bottom,
            )
            insets
        }
        androidx.core.view.ViewCompat.requestApplyInsets(binding.layoutMediaTypeLegend)

        val warningBaseBottom = binding.tvFilterWarning.paddingBottom
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(binding.tvFilterWarning) { view, insets ->
            val navBar = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.navigationBars())
            val strip = maxOf(navBar.bottom, VersionOverlayManager.reservedBottomPx(view.context))
            view.setPadding(view.paddingLeft, view.paddingTop, view.paddingRight, warningBaseBottom + strip)
            insets
        }
        androidx.core.view.ViewCompat.requestApplyInsets(binding.tvFilterWarning)
    }

    /**
     * Populates colored media-type letter meanings below the list for [resources].
     *
     * Returns true when [resources] produced a non-empty legend; an empty list hides the container.
     * Caller owns one-time display and manual dismissal gating via [OneTimeHintManager].
     */
    fun updateMediaTypeLegend(resources: List<MediaResource>): Boolean {
        val usedTypes = LinkedHashSet<MediaType>()
        resources.forEach { resource ->
            if (resource.id != FAVORITES_ENTRY_ID) {
                usedTypes.addAll(ResourceAdapter.letterBadgeTypes(activity, resource))
            }
        }
        val wasVisible = binding.layoutMediaTypeLegend.isVisible
        if (usedTypes.isEmpty()) {
            binding.tvMediaTypeLegend.text = ""
            binding.layoutMediaTypeLegend.isVisible = false
            if (wasVisible) {
                androidx.core.view.ViewCompat.requestApplyInsets(binding.rvResources)
            }
            return false
        }
        binding.tvMediaTypeLegend.text = MediaTypeColorCatalog.formatColoredLegend(activity, usedTypes)
        return true
    }

    /** Refreshes RecyclerView bottom inset after the media-type legend visibility changes. */
    fun refreshMediaTypeLegendInsets() {
        androidx.core.view.ViewCompat.requestApplyInsets(binding.rvResources)
    }

    /**
     * Filter-active banner: show a summary of the active type/media/name filters, or hide when none.
     * The parts carry no section captions and use the translated type and media names, the shape the
     * Browse strip already has (`BrowseStateUiUpdater.describeFilter`), so the whole sentence follows
     * the device language instead of spelling enum constants.
     */
    fun updateFilterWarning(state: MainState) {
        val showDeviceBanner = state.filterByResourceIds != null
        binding.layoutDeviceFilterBanner.isVisible = showDeviceBanner
        if (showDeviceBanner) {
            binding.tvDeviceFilterLabel.text = state.filterByDeviceLabel?.takeIf { it.isNotBlank() }
                ?: activity.getString(R.string.add_resource_my_devices)
        }
        val parts = listOfNotNull(
            state.filterByType?.let { types ->
                joinLabels(types.sortedBy { it.ordinal }.map { FilterResourceDialog.resourceTypeLabelRes(it) })
            },
            state.filterByMediaType?.let { mediaTypes ->
                joinLabels(mediaTypes.sortedBy { it.ordinal }.mapNotNull { mediaTypeLabelRes(it) })
            },
            state.filterByName?.takeIf { it.isNotBlank() }?.let { name -> "\"$name\"" }
        )
        if (parts.isNotEmpty()) {
            binding.tvFilterWarning.text = activity.getString(R.string.filters_active, parts.joinToString(" | "))
        }
        if (binding.tvFilterWarning.isVisible != parts.isNotEmpty()) {
            binding.tvFilterWarning.isVisible = parts.isNotEmpty()
            listOf(binding.rvResources, binding.layoutMediaTypeLegend, binding.tvFilterWarning)
                .forEach { androidx.core.view.ViewCompat.requestApplyInsets(it) }
        }
    }

    private fun joinLabels(labelRes: List<Int>): String? =
        labelRes.takeIf { it.isNotEmpty() }?.joinToString(", ") { activity.getString(it) }

    private companion object {
        /** Marks the Space cells this class owns, so a re-sync can tell them from layout children. */
        const val SEPARATOR_TAG = "s1549_control_bar_separator"
        const val FAVORITES_ENTRY_ID = -100L
    }
}

/**
 * The filter dialog never offers the binary types, so they have no name and drop out of the banner.
 * S4041: shared with the table's details panel, which names the same types.
 */
@StringRes
internal fun mediaTypeLabelRes(type: MediaType): Int? = when (type) {
    MediaType.IMAGE -> R.string.media_type_image
    MediaType.VIDEO -> R.string.media_type_video
    MediaType.AUDIO -> R.string.media_type_audio
    MediaType.GIF -> R.string.media_type_gif
    MediaType.TEXT -> R.string.media_type_text
    MediaType.PDF -> R.string.media_type_pdf
    MediaType.EPUB -> R.string.media_type_epub
    MediaType.OFFICE_DOCUMENT -> R.string.media_type_office_documents
    else -> null
}

private fun visibleVerticalBands(
    binding: ActivityMainBinding,
    tableBand: Pair<View, View>?,
): List<Pair<View, () -> View?>> = buildList {
    addIfPresent(binding.layoutControlButtons) { firstVisibleControlBarView(binding) }
    addIfPresent(binding.mainCollapsedPanelsRow) { firstVisibleCollapsedChip(binding) }
    addIfPresent(binding.mainProgramsPanel.root) { firstVisibleProgramsPanelView(binding) }
    addIfPresent(binding.mainStreamsPanel.root) { firstVisibleStreamsPanelView(binding) }
    addIfPresent(binding.tabResourceTypes) { activeResourceTabView(binding) }
    addIfPresent(binding.recordingIndicatorContainer.root) { firstVisibleRecordingView(binding) }
    addIfPresent(binding.layoutDeviceFilterBanner) { firstVisibleDeviceFilterView(binding) }
    addIfPresent(binding.mainFirstRunHints.cardFirstStepHint) { firstVisibleAddFolderView(binding) }
    appendContentBand(binding, tableBand, this)
    if (binding.mainStreamMiniControl.isVisible && binding.btnMainMiniPlayStop.isVisible) {
        add(binding.mainStreamMiniControl to { binding.btnMainMiniPlayStop })
    }
}

private fun MutableList<Pair<View, () -> View?>>.addIfPresent(container: View, target: () -> View?) {
    if (target() != null) add(container to target)
}

private fun firstVisibleControlBarView(binding: ActivityMainBinding): View? = listOf(
    binding.btnExit,
    binding.btnAddResource,
    binding.btnFilter,
    binding.btnUnifiedSearch,
    binding.btnRefresh,
    binding.btnMainDropdownMenu,
    binding.btnSettings,
    binding.btnToggleView,
    binding.btnFavorites,
    binding.btnHelp,
    binding.btnStartPlayer
).firstOrNull { it.isVisible && it.isFocusable }

private fun firstVisibleCollapsedChip(binding: ActivityMainBinding): View? = listOf(
    binding.chipProgramsCollapsed,
    binding.chipStreamsCollapsed,
    binding.chipFilterCollapsed
).firstOrNull { it.parent === binding.mainCollapsedPanelsRow && it.isVisible && it.isFocusable }

private fun firstVisibleProgramsPanelView(binding: ActivityMainBinding): View? {
    val panel = binding.mainProgramsPanel
    val visible = panel.root.isVisible && panel.programsPanelContent.isVisible
    return if (!visible) {
        null
    } else {
        panel.btnProgramsPanelMenu.takeIf { it.isVisible && it.isFocusable }
            ?: (0 until panel.programsPanelItems.childCount)
                .map { panel.programsPanelItems.getChildAt(it) }
                .firstOrNull { it.isVisible && it.isFocusable }
    }
}

private fun firstVisibleStreamsPanelView(binding: ActivityMainBinding): View? {
    val panel = binding.mainStreamsPanel
    val visible = panel.root.isVisible && panel.streamsPanelContent.isVisible
    return if (visible) panel.btnStreamsPanelEntry.takeIf { it.isVisible && it.isFocusable } else null
}

private fun activeResourceTabView(binding: ActivityMainBinding): View? {
    val tabs = binding.tabResourceTypes
    val strip = if (tabs.isVisible && tabs.tabCount > 0) tabs.getChildAt(0) as? ViewGroup else null
    return strip?.takeIf { it.childCount > 0 }?.let { tabStrip ->
        val selected = tabs.selectedTabPosition.coerceIn(0, tabStrip.childCount - 1)
        tabStrip.getChildAt(selected)?.takeIf { it.isVisible && it.isFocusable }
            ?: (0 until tabStrip.childCount)
                .map { tabStrip.getChildAt(it) }
                .firstOrNull { it.isVisible && it.isFocusable }
    }
}

private fun firstVisibleRecordingView(binding: ActivityMainBinding): View? {
    val rec = binding.recordingIndicatorContainer
    return if (!rec.root.isVisible) {
        null
    } else {
        listOf(
            rec.recordingIndicatorPauseResume,
            rec.recordingIndicatorStop,
            rec.recordingIndicatorCancel
        ).firstOrNull { it.isVisible && it.isFocusable }
    }
}

private fun firstVisibleDeviceFilterView(binding: ActivityMainBinding): View? =
    binding.btnClearDeviceFilter.takeIf {
        binding.layoutDeviceFilterBanner.isVisible && it.isVisible && it.isFocusable
    }

private fun firstVisibleAddFolderView(binding: ActivityMainBinding): View? {
    val hints = binding.mainFirstRunHints
    return hints.btnFirstStepAdd.takeIf { hints.cardFirstStepHint.isVisible && it.isVisible && it.isFocusable }
}

private fun appendContentBand(
    binding: ActivityMainBinding,
    tableBand: Pair<View, View>?,
    bands: MutableList<Pair<View, () -> View?>>
) {
    when {
        tableBand != null -> {
            val (tableContainer, tableHeader) = tableBand
            bands += tableContainer to { tableHeader }
        }
        firstVisibleResourceView(binding) != null -> {
            bands += binding.rvResources to { firstVisibleResourceView(binding) }
        }
        binding.emptyStateView.isVisible -> {
            bands += binding.emptyStateView to { binding.emptyStateView }
        }
        binding.errorStateView.isVisible -> {
            bands += binding.errorStateView to { binding.btnRetry }
        }
    }
}

private fun firstVisibleResourceView(binding: ActivityMainBinding): View? {
    val rv = binding.rvResources
    val hasItems = rv.isVisible && (rv.adapter?.itemCount ?: 0) > 0
    return if (!hasItems) {
        null
    } else {
        val firstPos = (rv.layoutManager as? LinearLayoutManager)?.findFirstVisibleItemPosition()
            ?.takeIf { it >= 0 } ?: 0
        rv.findViewHolderForAdapterPosition(firstPos)?.itemView ?: rv.getChildAt(0)
    }
}

private fun isDescendantOrSelf(view: View, container: View): Boolean {
    var current: View? = view
    while (current != null) {
        if (current === container) return true
        current = current.parent as? View
    }
    return false
}
