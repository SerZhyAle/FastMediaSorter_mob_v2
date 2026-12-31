package com.sza.fastmediasorter.ui.browse.managers

import android.view.View
import android.view.ViewGroup
import android.widget.Space
import androidx.core.view.children
import androidx.core.view.isVisible
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.ActivityBrowseBinding

/**
 * Adaptive priority+overflow controller for the Browse top command bar (S0374).
 *
 * Measures the bar container, runs [allocateCommandBar], force-hides the commands that do not
 * fit (push model), and exposes the overflow set so [ResourceOpsMenuManager] can surface those
 * commands in the "⋮" menu. The horizontal-scroll fallback is gone: a command is either on the
 * bar or in the menu, never clipped.
 *
 * Feature-gated commands (mic, play-random, create-*) are eligible only when their owning
 * collector reports so via [setFeatureEligibility]. Always-eligible commands (back, sort, filter,
 * refresh, toggle-view, select/deselect, play) participate unconditionally. Eligibility is held
 * authoritatively here rather than inferred from view visibility, which our own overflow hiding
 * would otherwise contaminate.
 *
 * btnPath (S1316) is a reserved anchor rather than an overflow candidate: it is the only way back
 * up the folder tree, so it must never be pushed into the "⋮" menu. Its width is subtracted from
 * the bar budget while it is visible, exactly like the btnResourceOps anchor.
 *
 * btnSearch (S2171) is reserved the same way: it is the sole entry point to live search, and
 * hiding it behind "⋮" on a narrow bar would defeat the "search in a couple of taps" contract.
 * Unlike btnPath it has no visibility gate, so its width is always subtracted from the budget.
 *
 * btnHelpHeader (S4328) is the same kind of anchor: the "?" is fixed at the bar's end and is never
 * an overflow candidate, so a budget that ignored it was one button wider than the bar and the
 * trailing commands were cut by the screen edge (S4767).
 *
 * Widths are natural widths, never the live ones: a LinearLayout squeezes its trailing children
 * when the row overflows, and a squeezed live width would tell the allocator that the row fits.
 */
class BrowseCommandOverflowManager(
    private val binding: ActivityBrowseBinding
) {

    /** Ids currently pushed off the bar into the overflow menu. */
    private val overflowedIds = mutableSetOf<Int>()

    /** Cached measured widths (incl. horizontal margins), captured while a bar cell was visible. */
    private val widthCache = mutableMapOf<Int, Int>()

    /** Authoritative eligibility for runtime-gated commands, set by their owning collectors. */
    private val featureGatedEligible = mutableMapOf<Int, Boolean>()

    /** Invoked after the visible/overflow partition changes (focus-chain repair hook). */
    var onOverflowChanged: (() -> Unit)? = null

    private var recomputing = false

    private var released = false

    /** Set when a natural-width probe moved a view's measured width away from the laid-out one. */
    private var probeDisturbedLayout = false

    // A named runnable so release() can pull it back out of the message queue: View.post survives
    // Activity.onDestroy while the layout is still attached, and its callback reaches into the
    // Activity binding that BaseActivity nulls on destroy (S4251).
    private val partitionRunnable = Runnable {
        try {
            if (!released) applyPartition()
        } finally {
            recomputing = false
        }
    }

    /** Visible cells and their laid-out widths as the last layout pass left them. */
    private var laidOutRow: List<Pair<Int, Int>> = emptyList()

    // A pass computed against an earlier row leaves it clipped until some state change happens to ask
    // again. The bar's own width is not enough to watch: a label that grows or a button shown late
    // keeps that width and still pushes the trailing anchor off the screen. An unchanged row asks
    // nothing, so a recompute that settles does not loop.
    private val rowChangeListener =
        View.OnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
            val row = binding.layoutControls.children
                .filter { it !is Space && it.visibility != View.GONE }
                .map { it.id to it.width }
                .toList()
            val rowChanged = row != laidOutRow
            laidOutRow = row
            if (rowChanged || right - left != oldRight - oldLeft) recompute()
        }

    init {
        binding.layoutControls.addOnLayoutChangeListener(rowChangeListener)
    }

    fun isOverflowed(viewId: Int): Boolean = viewId in overflowedIds

    /**
     * Report whether a runtime-gated command is currently feature-eligible. Does not recompute -
     * the caller pairs this with [recompute] after asserting the button's base visibility.
     */
    fun setFeatureEligibility(viewId: Int, eligible: Boolean) {
        featureGatedEligible[viewId] = eligible
    }

    /** Recompute the visible/overflow partition after layout settles. */
    fun recompute() {
        if (released || recomputing) return
        recomputing = true
        binding.layoutControls.post(partitionRunnable)
    }

    /**
     * Detach from the host Activity: drops the pending partition pass and the focus-chain hook so
     * nothing posted earlier can run against a destroyed Activity. Call before `super.onDestroy()`.
     */
    fun release() {
        released = true
        onOverflowChanged = null
        binding.layoutControls.removeOnLayoutChangeListener(rowChangeListener)
        binding.layoutControls.removeCallbacks(partitionRunnable)
    }

    private fun applyPartition() {
        probeDisturbedLayout = false
        val eligible = candidates().filter { c ->
            if (c.barView == null) return@filter false
            if (c.alwaysEligible) true else featureGatedEligible[c.menuId] == true
        }

        val available = binding.layoutControls.let {
            it.width - it.paddingStart - it.paddingEnd
        }
        // Everything on the bar that this pass cannot hide takes room: the anchors, and also any
        // command its owner left visible without reporting it eligible (S5413). GONE children are
        // skipped so a cached width does not shrink the budget, and Spaces only absorb leftovers.
        val allocatable = eligible.mapNotNullTo(HashSet()) { it.barView }
        val reserved = binding.layoutControls.children
            .filter { it !is Space && it.visibility != View.GONE && it !in allocatable }
            .sumOf { measuredWidthOf(it) }

        val slots = eligible.map { c ->
            CommandSlot(
                viewId = c.menuId,
                measuredWidthPx = measuredWidthOf(c.barView!!),
                priority = c.priority
            )
        }

        val allocation = allocateCommandBar(slots, available, reserved, MAX_VISIBLE_COMMAND_SLOTS)

        eligible.forEach { c ->
            val view = c.barView ?: return@forEach
            val shouldBeVisible = c.menuId in allocation.visibleIds
            if (view.isVisible != shouldBeVisible) {
                view.isVisible = shouldBeVisible
            }
        }

        overflowedIds.clear()
        overflowedIds.addAll(allocation.overflowIds)

        // A probe left a view measured at its natural width while the bar still holds the squeezed
        // layout; one re-layout reconciles them whether or not a visibility flip already asked for it.
        if (probeDisturbedLayout) binding.layoutControls.requestLayout()

        // S2989: always invoke onOverflowChanged so restitchBrowseControlChain runs after every
        // partition pass, keeping D-pad nextFocusLeft/nextFocusRight IDs in sync with button visibilities.
        onOverflowChanged?.invoke()
    }

    private fun measuredWidthOf(view: View): Int {
        val margins = (view.layoutParams as? ViewGroup.MarginLayoutParams)?.let {
            it.marginStart + it.marginEnd
        } ?: 0

        if (view.isVisible && view.measuredWidth > 0) {
            val total = probeNaturalWidth(view) + margins
            widthCache[view.id] = total
            return total
        }
        widthCache[view.id]?.let { return it }

        // Never measured while visible: force a one-off measure.
        val measured = probeNaturalWidth(view) + margins
        if (measured > 0) widthCache[view.id] = measured
        return measured
    }

    /**
     * Width the view asks for when nothing squeezes it. The live `measuredWidth` is not that: the
     * bar is a horizontal LinearLayout, which hands its trailing children whatever room is left, so
     * a button it already squeezed reports the squeezed width and the allocator would read an
     * overflowing row as one that fits (S4767).
     *
     * The height is pinned to the live one so the probe moves nothing but the width. A view that
     * was never measured has no live height; it is probed with an open height, which S1258 showed
     * poisons measuredHeight (TextView centers text against it while icons use the real height).
     * Either way the view is dirtied when the probe changed its measurement, so the next real
     * layout pass re-measures it.
     */
    private fun probeNaturalWidth(view: View): Int {
        val liveWidth = view.measuredWidth
        val liveHeight = view.measuredHeight
        val heightSpec = if (liveHeight > 0) {
            View.MeasureSpec.makeMeasureSpec(liveHeight, View.MeasureSpec.EXACTLY)
        } else {
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        }
        view.measure(View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED), heightSpec)
        val natural = view.measuredWidth
        if (natural != liveWidth || liveHeight <= 0) {
            view.forceLayout()
            probeDisturbedLayout = true
        }
        return natural
    }

    /**
     * Priority-ordered candidate commands (index 0 = highest priority, overflows last).
     * btnResourceOps, btnPath, btnSearch and btnHelpHeader are excluded: they are anchors, never
     * overflow candidates ([applyPartition] subtracts their widths from the bar budget instead).
     */
    private fun candidates(): List<Candidate> {
        val filterCell = binding.btnFilter.parent as? View
        var priority = 0
        fun next() = priority++
        return listOf(
            Candidate(R.id.btnBack, binding.btnBack, next(), alwaysEligible = true),
            Candidate(R.id.btnSort, binding.btnSort, next(), alwaysEligible = true),
            // Keep Slideshow directly reachable on the toolbar before Refresh/ToggleView overflow it.
            // Feature-gated for the paired watch alone, whose files the browse player cannot walk through.
            Candidate(R.id.btnPlay, binding.btnPlay, next(), alwaysEligible = false),
            Candidate(R.id.btnFilter, filterCell, next(), alwaysEligible = true),
            Candidate(R.id.btnRefresh, binding.btnRefresh, next(), alwaysEligible = true),
            // Feature-gated, not always-eligible: audio-only libraries force list mode, so the toggle
            // must vanish entirely (GONE) rather than linger disabled. Eligibility is reported from
            // BrowseStateUiUpdater per resource; an always-eligible toggle would be force-shown here,
            // overriding the GONE and leaving the dimmed-but-visible artifact.
            Candidate(R.id.btnToggleView, binding.btnToggleView, next(), alwaysEligible = false),
            Candidate(R.id.btnSelectAll, binding.btnSelectAll, next(), alwaysEligible = true),
            Candidate(R.id.btnDeselectAll, binding.btnDeselectAll, next(), alwaysEligible = false),
            Candidate(R.id.btnPlayRandom, binding.btnPlayRandom, next(), alwaysEligible = false),
            Candidate(R.id.btnMicRecord, binding.btnMicRecord, next(), alwaysEligible = false),
            Candidate(R.id.btnCreateFolder, binding.btnCreateFolder, next(), alwaysEligible = false),
            Candidate(R.id.btnCreateTextFile, binding.btnCreateTextFile, next(), alwaysEligible = false),
            Candidate(R.id.btnCreateDrawing, binding.btnCreateDrawing, next(), alwaysEligible = false)
        )
    }

    private companion object {
        // S5313: cap bar candidates at 6 (plus reserved Search, Overflow, Help, optional Path)
        // so wide tablets show a calm <=10-button bar instead of 13 crowded buttons.
        const val MAX_VISIBLE_COMMAND_SLOTS = 6
    }

    private data class Candidate(
        val menuId: Int,
        val barView: View?,
        val priority: Int,
        val alwaysEligible: Boolean
    )
}
