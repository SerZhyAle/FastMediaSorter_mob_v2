package com.sza.fastmediasorter.ui.launcher.grid

import android.content.res.ColorStateList
import android.os.Build
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.isVisible
import androidx.core.widget.TextViewCompat
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.ItemLauncherCellGadgetBinding
import com.sza.fastmediasorter.databinding.ItemLauncherCellShortcutBinding
import com.sza.fastmediasorter.databinding.ItemLauncherSectionHeaderBinding
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.launcher.LauncherCellKind
import com.sza.fastmediasorter.domain.model.launcher.LauncherCellUi
import com.sza.fastmediasorter.domain.model.launcher.LauncherContactAction
import com.sza.fastmediasorter.domain.model.launcher.LauncherResourceMode
import com.sza.fastmediasorter.ui.common.widget.CollapsibleMarker
import com.sza.fastmediasorter.ui.common.widget.FocusMaterialCardView
import com.sza.fastmediasorter.ui.icon.RecyclableIconTint
import kotlin.math.roundToInt

/**
 * S0404: fills [LauncherDesktopLayout] with cell views. Shortcuts draw an icon + label here, gadgets
 * get an empty framed container that [gadgetBinder] fills with the gadget's own view (Phase 06).
 * Every visual arrives pre-resolved on [LauncherCellUi] - this binder never touches PackageManager or
 * the repositories.
 *
 * Rebuilding every view on each emission is deliberate: the desktop is dozens of cells and only
 * changes when the user edits it, so the DiffUtil/ListAdapter machinery this replaced existed to serve
 * RecyclerView, not the user. Do not "restore" diffing here - it would buy nothing and reintroduce the
 * stale-bind problem that killed the RecyclerView renderer (ADR-9).
 *
 * S2686: [rootPool] hands the torn-down render's roots to the next one, which is a view pool and not a
 * step back toward diffing - nothing is compared, nothing is updated in place, and the tree is still
 * rebuilt whole. What keeps it clear of the stale-bind problem is that a pooled root is a blank: it is
 * re-bound in full, listeners included, so it can carry nothing from the cell it drew before. That
 * matters most where it is least visible - the edit-mode callbacks capture their [LauncherCellUi] and
 * delete or move a row by `cell.id`, and a rotation swaps the whole id set, so a root left with its
 * previous listeners would edit the orientation the user just left.
 */
/** FMSAND-5684: desktop cell presentation flags driven by launcher look settings. */
data class LauncherCellLook(
    val captionSize: String = AppSettings.DEFAULT_LAUNCHER_CAPTION_SIZE,
    val singleLineCaptions: Boolean = false,
    val strongFocusFrame: Boolean = false,
)

class LauncherCellViewBinder(
    private val onCellClick: (LauncherCellUi) -> Unit,
    private val onEmptySlotClick: (row: Int, col: Int) -> Unit = { _, _ -> },
    private val onRemoveClick: (LauncherCellUi) -> Unit = {},
    private val onCellDragStart: (android.view.View, LauncherCellUi) -> Unit = { _, _ -> },
    // S2301: a tap on a cell while editing. It opens that cell's edit menu; the drag stays on the long
    // press, so the two gestures never compete.
    private val onCellEditTap: (android.view.View, LauncherCellUi) -> Unit = { _, _ -> },
    // S0427: a resting shortcut cell's long press. Returns whether it was consumed, so a cell with
    // nothing to expand keeps behaving like an ordinary un-long-pressable cell.
    private val onCellLongPress: (View, LauncherCellUi) -> Boolean = { _, _ -> false },
    private val onAttachResizeHandle: (handle: android.view.View, cellUi: LauncherCellUi) -> Unit = { _, _ -> },
    // S1428: a tap on a section header folds it shut or opens it again.
    private val onSectionClick: (LauncherCellUi) -> Unit = {},
    // S1742: long press in normal mode or actions button in edit mode opens section actions sheet.
    private val onSectionLongClick: (View, LauncherCellUi) -> Boolean = { _, _ -> false },
) {

    /** Set by the host to inject a gadget's view into its cell; null renders an empty frame. */
    var gadgetBinder: ((LauncherCellUi, FrameLayout) -> Unit)? = null

    /**
     * S2686: asks the host whether a pooled container still holds the right gadget for this cell, and
     * re-points it at the cell if so. `true` keeps the live gadget view across the rebind; `false` sends
     * the pooled root back to the inflater.
     *
     * The host decides because it is the only side that knows what the view was built from: a gadget is
     * a registry key AND a resolved parameter, and the parameter is read per bind from the saved weather
     * place and the cell's own config row. Matching on the cell's `target` alone here would keep showing
     * the previous city after the user picked a new one.
     */
    var gadgetRebinder: ((LauncherCellUi, FrameLayout) -> Boolean)? = null

    /** S5193: whether edit-mode controls take the dense grid's compact floor; set by the host before [bind]. */
    var compactEditTargets: Boolean = false

    /** FMSAND-5684: caption size, line limit and strong focus frame; set by the host before [bind]. */
    var cellLook: LauncherCellLook = LauncherCellLook()

    /**
     * S1428: everything the rendered tree is a pure function of, in one named type.
     *
     * It replaced a `Triple` plus a loose `lastRows` field: `Triple` holds exactly three values, so the
     * row count already had to live beside it, and collapsed-state would have been a third parallel
     * field to keep in step with the other two. A property is now the only way to join the key, which is
     * what strategic §5.1.6 asks of every future input as well.
     */
    private data class RenderKey(
        val cells: List<LauncherCellUi>,
        val columns: Int,
        val editMode: Boolean,
        val rows: Int,
        val collapsedSections: Set<String>,
        val gadgetBackdropAlpha: Float,
        val compactEditTargets: Boolean,
        val cellLook: LauncherCellLook,
    )

    private var lastKey: RenderKey? = null

    /**
     * S2686: the roots of the render being torn down, offered back to the next one instead of a fresh
     * `LayoutInflater` pass. Keyed by kind and nothing finer on purpose - a root is a blank, not a cell:
     * whichever one comes out is re-bound in full, so it cannot carry anything from the cell it drew
     * before. That is also what keeps this inside ADR-9 rather than diffing under another name - no list
     * is compared, no subtree is updated in place, and the tree is still rebuilt whole every time.
     */
    private val rootPool = mutableMapOf<LauncherCellKind, ArrayDeque<View>>()

    /**
     * Rebuilds the desktop. Cheap to call repeatedly by design: the rendered tree is a pure function of
     * (cells, columns), so an unchanged pair is skipped.
     *
     * That guard is load-bearing, not an optimisation. The host has two collectors that both land here
     * on ON_START (cells and the density factor, both StateFlows, both replaying), plus rotation - so
     * every single return to Home would otherwise tear down and rebuild every cell two or three times,
     * destroying each gadget's view (and its just-started work) microseconds after creating it. Keeping
     * views alive across a Home visit is also what lets a gadget's own caches survive.
     */
    fun bind(
        container: LauncherDesktopLayout,
        cells: List<LauncherCellUi>,
        columns: Int,
        editMode: Boolean = false,
        viewportRows: Int = 0,
        collapsedSections: Set<String> = emptySet(),
        // S1904: the setting's own default, so a caller that does not pass one renders what the model
        // says rather than a second opinion about it.
        gadgetBackdropAlpha: Float = DEFAULT_GADGET_BACKDROP_ALPHA,
    ) {
        // S1428: every section is drawn expanded while arranging. A drop maps a pixel row straight to a
        // stored row (LauncherEditModeManager -> LauncherDesktopLayout.cellAt -> moveCell), so folding
        // rows away mid-edit would land each dragged cell exactly that many rows off - and collapsing is
        // what the desktop looks like, never what it stores (strategic §5.1.6). Folding here rather than
        // at the guard is also what keeps a toggle made while editing from rebuilding an identical tree.
        val foldedSections = if (editMode) emptySet() else collapsedSections
        val plan = LauncherGridGeometry.renderPlan(cells, foldedSections, columns)
        val occupied = LauncherGridGeometry.rowsForRendered(plan)
        val rows = rowsToShow(occupied, editMode, viewportRows)
        // S2660: edit mode scrolls into its spare rows on purpose, so there the content IS the whole
        // grid; at rest only the occupied rows may size the canvas, or the viewport floor below turns
        // its rounding remainder into scroll travel over empty space.
        val contentRows = if (editMode) rows else occupied
        // The row count joins the guard rather than [viewportRows] itself: a viewport that changed
        // without changing how many rows are drawn - a few pixels of inset, a rotation on a square
        // screen - must not tear down every gadget for an identical render.
        val key = RenderKey(
            cells = cells,
            columns = columns,
            editMode = editMode,
            rows = rows,
            collapsedSections = foldedSections,
            gadgetBackdropAlpha = gadgetBackdropAlpha,
            compactEditTargets = compactEditTargets,
            cellLook = cellLook,
        )
        if (lastKey == key) return
        // S2686: read before [lastKey] is overwritten - the pool is only safe between two resting
        // renders, and it is the OUTGOING render's mode that says whether its roots carry edit-mode
        // decorations. [decorateForEdit] adds the scrim, the badge and the handle as children and
        // removes none of them, so a root that passed through it twice would carry two of each.
        val pooledFromRest = lastKey?.editMode == false && !editMode
        lastKey = key
        harvestRoots(container, pooledFromRest)
        container.removeAllViews()
        val compactRowIndices = if (editMode) {
            emptySet()
        } else {
            plan.groupBy { it.renderRow }
                .filterValues { rowCells -> rowCells.isNotEmpty() && rowCells.all { it.isFoldedDrawer } }
                .keys
        }
        container.columns = columns
        container.rows = rows
        container.contentRows = contentRows
        container.compactRowIndices = compactRowIndices
        val inflater = LayoutInflater.from(container.context)
        var reusedRoots = 0
        plan.forEach { rendered ->
            val item = rendered.item
            val kind = item.cell.kind
            // S2686: a blank of the right kind, pooled or freshly inflated - the binders below cannot
            // tell the two apart, because each one rewrites every visual and every listener it owns.
            val pooledRoot = takeRoot(item)
            if (pooledRoot != null) reusedRoots++
            val root = pooledRoot ?: inflateRoot(inflater, container, kind)
            val view = when (kind) {
                LauncherCellKind.SHORTCUT -> bindShortcut(root, container, item, gadgetBackdropAlpha)
                LauncherCellKind.GADGET -> bindGadget(root, item, reused = pooledRoot != null)
                LauncherCellKind.SECTION ->
                    bindSection(
                        root,
                        container,
                        item,
                        item.cell.target in foldedSections,
                        editMode,
                        gadgetBackdropAlpha,
                    )
            }
            applyCellSurface(view, item, editMode, gadgetBackdropAlpha)
            if (editMode) decorateForEdit(inflater, view, item)
            container.addView(
                view,
                LauncherDesktopLayout.CellLayoutParams(
                    // S1428: the drawn row, not the stored one - collapsing lifts everything below a
                    // folded section without rewriting a single position (strategic §5.1.6).
                    row = rendered.renderRow,
                    // S1645: the drawn column, for the same reason as the drawn row above - a packed
                    // header sits beside the previous one, not at the column it is stored at.
                    col = rendered.renderCol,
                    // S1428: the span the same helper reports to the empty-slot sweep, so layout and
                    // occupancy can never disagree about which squares a header covers.
                    spanW = LauncherGridGeometry.renderSpanW(item.cell, columns),
                    spanH = item.cell.spanH,
                    packedSlotIndex = rendered.packedSlotIndex,
                    packedSlotCount = rendered.packedSlotCount,
                ),
            )
        }
        if (editMode) addEmptySlots(inflater, container, plan, columns)
        // S2686: a desktop that shrank leaves blanks nobody took. Dropping them here rather than at the
        // next harvest is what keeps this a hand-off between two renders instead of a cache that outlives
        // the desktop it was filled from.
        rootPool.clear()
    }

    /**
     * S2686: moves the outgoing render's cell roots into [rootPool], or empties it when the pair of
     * renders is not one the pool may cross (see the call site).
     *
     * A child carrying no kind tag is skipped rather than pooled: those are the empty slots of an edit
     * render, which are not cells and are never handed to a cell binder.
     */
    private fun harvestRoots(container: LauncherDesktopLayout, pooled: Boolean) {
        rootPool.clear()
        if (!pooled) return
        for (index in 0 until container.childCount) {
            val child = container.getChildAt(index)
            val kind = child.getTag(R.id.launcher_cell_kind_tag) as? LauncherCellKind ?: continue
            rootPool.getOrPut(kind) { ArrayDeque() }.addLast(child)
        }
    }

    /**
     * S2686: a blank for [item] from the outgoing render, or null when the pool has none the cell can
     * take.
     *
     * A GADGET root passes through [gadgetRebinder] first, because its content is the host's and only
     * the host can say whether the container still matches. A refusal drops the root rather than
     * emptying it: the caller then inflates, which is exactly the path a fresh gadget already takes.
     */
    private fun takeRoot(item: LauncherCellUi): View? {
        val pool = rootPool[item.cell.kind]
        if (pool == null || item.cell.kind != LauncherCellKind.GADGET) return pool?.removeFirstOrNull()
        // The whole pool is offered rather than only its head: a rotation reorders the desktop, so the
        // first gadget root out is rarely the one this cell wants, and popping blindly would throw away
        // a live gadget view that the very next cell was about to reclaim.
        val match = pool.firstOrNull { acceptsGadget(item, it) }
        if (match != null) pool.remove(match)
        return match
    }

    /** S2686: whether the host will keep [root]'s gadget for [item]; re-points the gadget when it will. */
    private fun acceptsGadget(item: LauncherCellUi, root: View): Boolean {
        val gadgetContainer = ItemLauncherCellGadgetBinding.bind(root).gadgetContainer
        return gadgetRebinder?.invoke(item, gadgetContainer) == true
    }

    /** S2686: a fresh root, tagged so [harvestRoots] can return it to the pool of its own kind. */
    private fun inflateRoot(
        inflater: LayoutInflater,
        container: LauncherDesktopLayout,
        kind: LauncherCellKind,
    ): View {
        val layoutRes = when (kind) {
            LauncherCellKind.SHORTCUT -> R.layout.item_launcher_cell_shortcut
            LauncherCellKind.GADGET -> R.layout.item_launcher_cell_gadget
            LauncherCellKind.SECTION -> R.layout.item_launcher_section_header
        }
        val root = inflater.inflate(layoutRes, container, false)
        root.setTag(R.id.launcher_cell_kind_tag, kind)
        return root
    }

    /**
     * S1100/S1173: the card look is an editing affordance, not a permanent decoration. At rest the
     * desktop reads cleaner without it (owner, 2026-07-18), and since S1173 a shortcut is fully
     * transparent so the wallpaper shows through it (owner, 2026-07-29) - contrast lives in the icon's
     * and caption's own contour instead. Edit mode brings the card back for both kinds, because the
     * surface, stroke and elevation are what make cell boundaries and drop targets visible while
     * arranging.
     *
     * One switch owns the whole resting-versus-editing appearance on purpose: when the stroke lived here
     * and the background in the layout, the two could disagree about which mode the cell was in.
     *
     * S1904: a gadget's resting surface is the [gadgetBackdropAlpha] setting rather than the opaque
     * one the layout inflates - at 0% the wallpaper shows through it exactly as it does through a
     * shortcut, and nothing but the gadget's own content is drawn (owner, 2026-08-21). Edit mode is
     * unchanged: the card comes back for both kinds, because the surface, stroke and elevation are what
     * make cell boundaries and drop targets visible while arranging.
     */
    private fun applyCellSurface(
        view: View,
        item: LauncherCellUi,
        editMode: Boolean,
        gadgetBackdropAlpha: Float,
    ) {
        val card = view as? MaterialCardView ?: return
        if (card is FocusMaterialCardView) {
            card.setStrongFocusFrame(cellLook.strongFocusFrame)
        }
        if (!editMode) {
            card.strokeWidth = 0
            if (item.cell.kind == LauncherCellKind.GADGET) applyGadgetBackdrop(card, gadgetBackdropAlpha)
        } else if (item.cell.kind == LauncherCellKind.SHORTCUT) {
            // A gadget's own layout already carries the surface, stroke and lift in both modes, and the
            // inflated 1dp stroke is intact here because a mode change re-inflates every cell. So only a
            // shortcut - transparent at rest since S1173 - needs the card look put back for arranging.
            card.setCardBackgroundColor(
                MaterialColors.getColor(card, com.google.android.material.R.attr.colorSurface),
            )
            card.cardElevation = card.resources.getDimension(R.dimen.launcher_cell_edit_elevation)
        }
    }

    /**
     * S1904: the resting backdrop of one gadget cell. The elevation goes with the fill because a shadow
     * is a frame too - a fully transparent card still outlines itself with the lift the layout inflates,
     * which is the border the owner asked to be rid of at rest. Edit mode never reaches here, and a mode
     * change re-inflates every cell, so the card look needs no restoring on the way back.
     */
    private fun applyGadgetBackdrop(card: MaterialCardView, alpha: Float) {
        val clamped = alpha.coerceIn(0f, 1f)
        val surface = MaterialColors.getColor(card, com.google.android.material.R.attr.colorSurfaceVariant)
        val opacity = (clamped * OPAQUE_ALPHA).roundToInt()
        card.setCardBackgroundColor(ColorUtils.setAlphaComponent(surface, opacity))
        card.cardElevation = 0f
        if (clamped > 0f) {
            val outline = MaterialColors.getColor(card, com.google.android.material.R.attr.colorOutline)
            val strokeAlpha = (clamped * REST_STROKE_ALPHA_SCALE * OPAQUE_ALPHA)
                .roundToInt()
                .coerceAtLeast(MIN_REST_STROKE_ALPHA)
            card.strokeWidth = card.resources.getDimensionPixelSize(R.dimen.launcher_cell_rest_stroke_width)
            card.strokeColor = ColorUtils.setAlphaComponent(outline, strokeAlpha)
        } else {
            card.strokeWidth = 0
        }
    }

    /** S2253: decorative plates share the backdrop setting without fading their readable foreground. */
    private fun applyBackdropAlpha(view: View, alpha: Float) {
        view.background?.mutate()?.alpha = (alpha.coerceIn(0f, 1f) * OPAQUE_ALPHA).roundToInt()
    }

    /**
     * Edit mode shows two spare rows past the last occupied one, so the desktop can always grow
     * downward (strategic §3.3 - one screen plus scroll, no pages), and never fewer rows than the
     * viewport covers, so arranging never faces a strip of bare wallpaper that cannot take a cell
     * (S1288). The two rules are a maximum rather than a sum: on a desktop already taller than the
     * screen the spare rows win and the behaviour is what it always was.
     *
     * S2387: at rest, the canvas spans at least [viewportRows] so long-press and slot targeting work
     * anywhere on visible desktop space below all shortcuts, while empty slot affordances remain edit-only.
     *
     * S2660: what this returns addresses touches, it does not size the canvas. The height comes from
     * LauncherDesktopLayout.contentRows, which at rest is [occupied] alone.
     */
    private fun rowsToShow(
        occupied: Int,
        editMode: Boolean,
        viewportRows: Int,
    ): Int {
        if (!editMode) return maxOf(occupied, viewportRows)
        return maxOf(occupied + SPARE_EDIT_ROWS, viewportRows)
    }

    /**
     * Empty squares are derived from geometry, never stored or emitted: a free square is simply a
     * coordinate no cell covers. That is the whole point of the 2D container (ADR-9) - the alternative,
     * synthetic "empty slot" items in the data stream, would put layout state in the ViewModel.
     */
    private fun addEmptySlots(
        inflater: LayoutInflater,
        container: LauncherDesktopLayout,
        plan: List<LauncherGridGeometry.RenderedCell>,
        columns: Int,
    ) {
        val taken = HashSet<Long>(plan.size * MAX_FOOTPRINT_SQUARES)
        plan.forEach { rendered ->
            // Same footprint the renderer lays out, from the same helper - a private copy of these
            // clamps here would mark a different square than the one on screen (see [footprint]).
            val footprint = LauncherGridGeometry.footprintOfRendered(rendered, columns)
            footprint.rows.forEach { r ->
                footprint.cols.forEach { c -> taken.add(key(r, c)) }
            }
        }
        for (row in 0 until container.rows) {
            for (col in 0 until columns) {
                if (taken.contains(key(row, col))) continue
                val slot = inflater.inflate(R.layout.item_launcher_cell_empty, container, false)
                slot.contentDescription = container.context.getString(R.string.launcher_edit_empty_slot)
                slot.setOnClickListener { onEmptySlotClick(row, col) }
                container.addView(slot, LauncherDesktopLayout.CellLayoutParams(row, col, 1, 1))
            }
        }
    }

    private fun key(row: Int, col: Int): Long = row.toLong() shl KEY_SHIFT or col.toLong()

    /**
     * The remove badge is a child of the cell view, not of the grid: it must sit on top of whatever the
     * cell draws, including a gadget that owns its own touches.
     */
    private fun decorateForEdit(
        inflater: LayoutInflater,
        view: android.view.View,
        item: LauncherCellUi,
    ) {
        // Every cell root is a MaterialCardView, which extends FrameLayout - the badge needs a frame to
        // sit on top of the cell's content instead of beside it.
        if (view !is FrameLayout) return
        // S1096: while editing, a single transparent scrim over the cell's content intercepts every
        // touch so the cell's own action never fires. The shortcut root is guarded at the ViewModel too,
        // but an interactive gadget (ADR-5) owns the taps inside its own view - a clock tap would launch
        // the alarm mid-edit and swallow the long-press needed to drag it. The scrim is the one place
        // that neutralises both, and it carries the drag gesture so a gadget cannot steal it first.
        val editScrim = android.view.View(view.context).apply {
            isClickable = true
            isLongClickable = true
            importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
            // The cell still never launches while editing - the tap opens its edit menu instead.
            setOnClickListener { onCellEditTap(view, item) }
            setOnLongClickListener {
                onCellDragStart(view, item)
                true
            }
        }
        // S2305: the section header is the one cell whose own content must outrank the scrim. A
        // ViewGroup hit-tests its children in reverse index order at equal Z, so a scrim appended last
        // takes every touch - including the actions button that is the only way to rename, reorder or
        // remove a section while editing. First child instead: the header's own views are then hit-tested
        // above it, and since the strip is not clickable, every touch that misses the button still falls
        // through to the scrim and keeps the cell's edit tap and drag.
        val scrimIndex = if (item.cell.kind == LauncherCellKind.SECTION) {
            0
        } else {
            view.childCount
        }
        view.addView(
            editScrim,
            scrimIndex,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        // S5193: a section header gets no badge - its actions button is its one edit control, whose menu
        // removes the header, and a badge in the same corner would cover that button's target.
        if (item.cell.kind != LauncherCellKind.SECTION) {
            // Added after the scrim so it draws and handles touches on top of it.
            val badge = inflater.inflate(R.layout.item_launcher_cell_remove_badge, view, false)
            LauncherEditControlSizing.applyBadge(badge, compactEditTargets)
            badge.contentDescription = removeDescriptionFor(view)
            badge.setOnClickListener { onRemoveClick(item) }
            view.addView(badge)
        }

        // S1093: only gadgets resize; a shortcut stays 1x1 and gets no handle. The handle is the last
        // child so its drag is taken before the scrim's move gesture underneath it.
        if (item.cell.kind == LauncherCellKind.GADGET) {
            val handle = inflater.inflate(R.layout.item_launcher_cell_resize_handle, view, false)
            LauncherEditControlSizing.applyResizeHandle(handle, compactEditTargets)
            handle.contentDescription = view.context.getString(R.string.launcher_edit_resize_handle)
            view.addView(handle)
            onAttachResizeHandle(handle, item)
        }
    }

    /**
     * Names the cell the badge would remove, reusing whatever that cell already announces. Without the
     * name every badge on the desktop reads out identically, which tells a screen-reader user what the
     * button does but not which of a dozen cells it does it to.
     */
    private fun removeDescriptionFor(view: android.view.View): CharSequence {
        val label = view.contentDescription
        return if (label.isNullOrBlank()) {
            view.context.getString(R.string.launcher_edit_remove_cell)
        } else {
            view.context.getString(R.string.launcher_edit_remove_cell_named, label)
        }
    }

    private fun bindShortcut(
        root: View,
        container: LauncherDesktopLayout,
        item: LauncherCellUi,
        backdropAlpha: Float,
    ): android.view.View {
        val binding = ItemLauncherCellShortcutBinding.bind(root)
        applyShortcutLayoutScaling(binding, container)
        val visual = item.visual
        // S1173: the dim goes on the icon and the caption, never on the root. With no card behind them
        // the root's alpha would fade their contour too, and an unavailable cell would stop being
        // readable over a busy wallpaper - which is the one case where the user most needs to read it.
        val contentAlpha = if (visual == null || item.targetUnavailable) UNAVAILABLE_ALPHA else FULL_ALPHA
        binding.cellIcon.alpha = contentAlpha
        binding.cellLabel.alpha = contentAlpha
        if (visual == null) {
            // Only a SHORTCUT can be "unavailable" this way: LauncherCellUi.visual is null for every
            // GADGET by contract, so this check must never gate the gadget path.
            binding.cellLabel.setText(R.string.launcher_home_cell_unavailable)
            binding.cellIcon.setImageResource(R.drawable.ic_launcher_mode)
        } else {
            binding.cellLabel.text = visual.label
            if (visual.iconDrawable != null) {
                binding.cellIcon.setImageDrawable(visual.iconDrawable)
            } else {
                binding.cellIcon.setImageResource(visual.iconRes ?: R.drawable.ic_launcher_mode)
            }
        }
        binding.cellLabel.maxLines = resolveCaptionMaxLines(
            label = binding.cellLabel.text,
            specMaxLines = binding.cellLabel.maxLines,
        )
        // S2889: written on EVERY path, not only where an accent exists. The binder pools and rebinds cell
        // roots, so a pooled root that carried a sub-program's tone last render would keep it under whatever
        // app icon, contact photo or stream favicon lands in it next - a colour on something that is not a
        // sub-program at all. Clearing is the half that makes the tint safe, not an optimisation.
        // S3080: it clears through a colour filter, because clearing the view's tint list also erased the
        // `android:tint` every `ico_*` resource glyph declares, leaving the whole Resources section black.
        RecyclableIconTint.apply(
            binding.cellIcon,
            visual?.accentRes?.let { ContextCompat.getColor(binding.root.context, it) },
        )
        bindMonogram(binding, visual?.monogramSeed)
        bindModeBadge(binding, item)
        applyBackdropAlpha(binding.cellLabel, backdropAlpha)
        binding.root.contentDescription = describe(binding, item)
        binding.root.setOnClickListener { onCellClick(item) }
        binding.root.setOnLongClickListener { onCellLongPress(binding.root, item) }
        nameLongPressForAccessibility(binding.root, item)
        return binding.root
    }

    /**
     * S1757: scales shortcut icon, monogram, mode badge, vertical padding, and label margin
     * proportionally to the desktop container's cell size so up to 2 lines of text fit in dense grid.
     *
     * S4475: the caption is scaled here too - its size, line count and horizontal paddings - from the
     * same spec, because the line count is only true together with the icon size it was fitted to. The
     * user's font scale is an input: the caption is in sp and the enlarged-font case is where two lines
     * stopped fitting.
     */
    private fun applyShortcutLayoutScaling(
        binding: ItemLauncherCellShortcutBinding,
        container: LauncherDesktopLayout,
    ) {
        val density = binding.root.resources.displayMetrics.density
        if (density <= 0f) return
        val cellSizePx = container.currentCellSize()
        val cellSizeDp = if (cellSizePx > 0) cellSizePx / density else LauncherGridGeometry.BASE_CELL_DP
        val spec = LauncherGridGeometry.shortcutLayoutSpec(
            cellSizeDp = cellSizeDp,
            fontScale = binding.root.resources.configuration.fontScale,
            captionSize = cellLook.captionSize,
            singleLineCaptions = cellLook.singleLineCaptions,
        )

        val iconPx = (spec.iconSizeDp * density).toInt()
        binding.cellIcon.layoutParams.width = iconPx
        binding.cellIcon.layoutParams.height = iconPx

        binding.cellMonogram.layoutParams.width = iconPx
        binding.cellMonogram.layoutParams.height = iconPx
        binding.cellMonogram.setTextSize(TypedValue.COMPLEX_UNIT_SP, spec.monogramTextSizeSp)

        val badgePx = (spec.modeBadgeSizeDp * density).toInt()
        binding.cellModeBadge.layoutParams.width = badgePx
        binding.cellModeBadge.layoutParams.height = badgePx

        val padVertPx = (spec.contentPaddingVerticalDp * density).toInt()
        val padHorPx = (spec.contentPaddingHorizontalDp * density).toInt()
        binding.cellContentLayout.setPadding(padHorPx, padVertPx, padHorPx, padVertPx)

        val labelMarginTopPx = (spec.labelMarginTopDp * density).toInt()
        val labelParams = binding.cellLabel.layoutParams as? ViewGroup.MarginLayoutParams
        if (labelParams != null && labelParams.topMargin != labelMarginTopPx) {
            labelParams.topMargin = labelMarginTopPx
            binding.cellLabel.layoutParams = labelParams
        }
        applyCaptionScaling(binding, spec, density)
    }

    /**
     * S4475: written on every bind like the rest of the scaling - a pooled root must not keep the caption
     * size, line count or plate paddings of the cell it drew before. The line count is what turns a cut
     * into an ellipsis: `ellipsize=end` marks only the last allowed line, so a caption laid out on two
     * lines but given room for one showed the first line bare and lost the line that would have ended
     * in "..".
     */
    private fun applyCaptionScaling(
        binding: ItemLauncherCellShortcutBinding,
        spec: LauncherGridGeometry.ShortcutCellLayoutSpec,
        density: Float,
    ) {
        val plateHorPx = (spec.labelPlatePaddingHorizontalDp * density).toInt()
        val plateVertPx = (spec.labelPlatePaddingVerticalDp * density).toInt()
        binding.cellLabel.setPadding(plateHorPx, plateVertPx, plateHorPx, plateVertPx)
        binding.cellLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, spec.labelTextSizeSp)
        binding.cellLabel.maxLines = spec.labelMaxLines
    }

    /**
     * S4475: a section header in a dense grid. The strip is a fixed two cells wide, so what a longer title
     * can be given is the width the chevron and the insets take - and then a smaller size, which the
     * autosize range lets the title reach before its ellipsis shows. Written every bind, for the same
     * pooled-root reason as the shortcut scaling above.
     */
    private fun applySectionHeaderScaling(
        binding: ItemLauncherSectionHeaderBinding,
        container: LauncherDesktopLayout,
    ) {
        val density = binding.root.resources.displayMetrics.density
        if (density <= 0f) return
        val cellSizePx = container.currentCellSize()
        val cellSizeDp = if (cellSizePx > 0) cellSizePx / density else LauncherGridGeometry.BASE_CELL_DP
        val spec = LauncherGridGeometry.sectionHeaderLayoutSpec(cellSizeDp)

        val insetPx = (spec.rootInsetHorizontalDp * density).toInt()
        binding.root.setPadding(insetPx, binding.root.paddingTop, insetPx, binding.root.paddingBottom)
        val stripPx = (spec.stripPaddingHorizontalDp * density).toInt()
        binding.sectionStrip.setPadding(
            stripPx,
            binding.sectionStrip.paddingTop,
            stripPx,
            binding.sectionStrip.paddingBottom,
        )
        val chevronPx = (spec.chevronSizeDp * density).toInt()
        binding.sectionChevron.layoutParams.width = chevronPx
        binding.sectionChevron.layoutParams.height = chevronPx
        TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
            binding.sectionTitle,
            spec.titleMinTextSizeSp.toInt(),
            spec.titleMaxTextSizeSp.toInt(),
            TITLE_AUTOSIZE_STEP_SP,
            TypedValue.COMPLEX_UNIT_SP,
        )
    }

    /**
     * S1424: the long press must not be the only way into a cell's menu (strategic 6.3).
     *
     * Naming the platform's own long-click action both announces what the gesture does and puts the
     * menu in the accessibility actions list, so a screen-reader user reaches it without performing
     * a timed gesture. It is attached here, before any command kind is read, so app cells get it
     * too - a menu only some neighbouring cells announced would be worse than none.
     */
    private fun nameLongPressForAccessibility(view: View, item: LauncherCellUi) {
        ViewCompat.replaceAccessibilityAction(
            view,
            AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_LONG_CLICK,
            view.context.getString(R.string.launcher_home_cell_actions),
        ) { _, _ -> onCellLongPress(view, item) }
    }

    private fun bindGadget(
        root: View,
        item: LauncherCellUi,
        reused: Boolean,
    ): android.view.View {
        val binding = ItemLauncherCellGadgetBinding.bind(root)
        // S2686: a reused container already holds its gadget, and [gadgetBinder] appends rather than
        // replaces - calling it again would stack a second copy of the gadget on top of the first.
        if (!reused) gadgetBinder?.invoke(item, binding.gadgetContainer)
        return binding.root
    }

    /**
     * S1428: deliberately not routed through [bindShortcut]. That path attaches the long-click listener
     * and [nameLongPressForAccessibility] before the command kind is read, and strategic §6.8 ruled the
     * header explicitly not long-pressable - staying out of the path is what makes that true, rather
     * than an exception inside it that ADR-2 forbids.
     */
    private fun bindSection(
        root: View,
        container: LauncherDesktopLayout,
        item: LauncherCellUi,
        collapsed: Boolean,
        editMode: Boolean,
        backdropAlpha: Float,
    ): android.view.View {
        val binding = ItemLauncherSectionHeaderBinding.bind(root)
        binding.root.foreground = if (cellLook.strongFocusFrame) {
            ContextCompat.getDrawable(binding.root.context, R.drawable.focus_frame_strong_background)
        } else {
            null
        }
        applySectionHeaderScaling(binding, container)
        val title = item.visual?.label
            ?: container.context.getString(R.string.launcher_home_cell_unavailable)
        binding.sectionTitle.text = title
        // S1664: set, never animated. [bind] rebuilds every cell view on each emission, so there is no
        // previous chevron to turn - it is inflated fresh and simply arrives already at its state. An
        // animation here would play on a view the user has not seen yet, on every unrelated rebind.
        CollapsibleMarker.apply(binding.sectionChevron, expanded = !collapsed)
        applyBackdropAlpha(binding.sectionTitle.parent as View, backdropAlpha)
        ViewCompat.setAccessibilityHeading(binding.root, true)
        binding.root.setOnClickListener { onSectionClick(item) }
        announceSectionState(binding.root, title, collapsed)

        if (!editMode) {
            binding.root.setOnLongClickListener { onSectionLongClick(binding.root, item) }
            nameSectionActionsForAccessibility(binding.root, item)
        } else {
            binding.sectionActionsSlot.isVisible = true
            binding.sectionActionsButton.isVisible = true
            binding.sectionActionsButton.setOnClickListener {
                onSectionLongClick(binding.sectionActionsButton, item)
            }
            binding.root.setOnLongClickListener {
                onCellDragStart(binding.root, item)
                true
            }
            // S3204: an accessibility action cannot aim a drop, so it opens the section menu instead,
            // whose move rows carry the same whole-section reorder in edit mode.
            nameSectionActionsForAccessibility(binding.root, item)
        }
        return binding.root
    }

    private fun nameSectionActionsForAccessibility(view: View, item: LauncherCellUi) {
        ViewCompat.replaceAccessibilityAction(
            view,
            AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_LONG_CLICK,
            view.context.getString(R.string.launcher_section_actions_title),
        ) { _, _ -> onSectionLongClick(view, item) }
    }

    /**
     * S1428: whether the section is folded is state on a heading, not an action on it - strategic §6.8
     * keeps the header explicitly not long-pressable, so nothing here may announce an action.
     *
     * Split by platform version the same way [CollapsibleSectionHeader] splits it: TalkBack does not read
     * a state description below API 30, and the launcher ships to minSdk 26, so on those devices the
     * state has to ride along in the content description or it is never spoken at all.
     *
     * Both go on the root rather than the caption: the root is the focusable node TalkBack reads.
     */
    private fun announceSectionState(root: View, title: CharSequence, collapsed: Boolean) {
        val stateRes = if (collapsed) {
            R.string.collapsible_section_state_collapsed
        } else {
            R.string.collapsible_section_state_expanded
        }
        val stateText = root.context.getText(stateRes)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            root.contentDescription = title
            ViewCompat.setStateDescription(root, stateText)
        } else {
            root.contentDescription = "$title, $stateText"
        }
    }

    /**
     * S1176: a person is drawn as their initials over a colour, because a shared glyph would make every
     * contact cell look identical and the name under it is one line of small text.
     *
     * The colour is picked from the theme's own container roles rather than a hand-written palette, so
     * it stays legible in light and dark alike; the seed decides which role, so the same person keeps
     * the same colour across restarts, devices and a later rename.
     *
     * Colour is never the sole difference between two contacts - the name is always under the disc, and
     * the initials themselves are on it (strategic §3.2, accessibility).
     */
    private fun bindMonogram(binding: ItemLauncherCellShortcutBinding, seed: String?) {
        binding.cellMonogram.isVisible = seed != null
        // The icon and the disc share the same 44dp box: showing both would stack a glyph on initials.
        binding.cellIcon.isVisible = seed == null
        if (seed == null) return
        val view = binding.cellMonogram
        // Rem-mapped rather than absolute: hashCode() can be Int.MIN_VALUE, whose absolute value is
        // still negative, and that would index off the front of the list.
        val role = MONOGRAM_ROLES[((seed.hashCode() % MONOGRAM_ROLES.size) + MONOGRAM_ROLES.size) % MONOGRAM_ROLES.size]
        view.backgroundTintList = ColorStateList.valueOf(MaterialColors.getColor(view, role.first))
        view.setTextColor(MaterialColors.getColor(view, role.second))
        view.text = initialsOf(binding.cellLabel.text)
    }

    /**
     * First letters of the first two words. A number-only contact has digits for a label and gets its
     * leading digits, which is still a stable, distinguishing mark - better than a shared placeholder.
     */
    private fun initialsOf(label: CharSequence): String = label.toString().trim()
        .split(WHITESPACE)
        .filter { it.isNotEmpty() }
        .take(MONOGRAM_LETTERS)
        .joinToString("") { it.first().uppercaseChar().toString() }

    /**
     * The badge is the only thing telling two cells for the same resource apart, so it has to be
     * spoken - a purely visual badge would make them identical to a screen reader.
     */
    private fun describe(binding: ItemLauncherCellShortcutBinding, item: LauncherCellUi): CharSequence {
        // A contact cell says what tapping it does, not just whose name is on it (strategic §11.5).
        val label = item.visual?.spokenLabel ?: binding.cellLabel.text
        val context = binding.root.context
        val modeRes = item.modeBadge?.let { modeLabelRes(it) }
            ?: item.contactAction?.let { contactActionLabelRes(it) }
        val described = modeRes
            ?.let { context.getString(R.string.launcher_home_cell_with_mode, label, context.getString(it)) }
            ?: label
        // The dimmed tile is the only visual mark, so a screen reader has to be told in words.
        return if (item.targetUnavailable) {
            context.getString(
                R.string.launcher_home_cell_with_mode,
                described,
                context.getString(R.string.launcher_home_cell_unavailable),
            )
        } else {
            described
        }
    }

    private fun bindModeBadge(binding: ItemLauncherCellShortcutBinding, item: LauncherCellUi) {
        val mode = item.modeBadge
        val contactAction = item.contactAction
        val isContactBadge = contactAction != null && contactAction != LauncherContactAction.PROFILE
        val isVisible = mode != null || isContactBadge

        binding.cellModeBadge.isVisible = isVisible
        if (!isVisible) return

        if (mode != null) {
            binding.cellModeBadge.setImageResource(
                when (mode) {
                    LauncherResourceMode.BROWSE -> R.drawable.ic_open_in_browse
                    LauncherResourceMode.SLIDESHOW -> R.drawable.ic_slideshow
                    LauncherResourceMode.PLAY -> R.drawable.ic_play
                }
            )
        } else if (contactAction != null) {
            val messengerDrawable = item.visual?.badgeDrawable
                ?.takeIf { contactAction == LauncherContactAction.MESSAGE }
            if (messengerDrawable != null) {
                binding.cellModeBadge.setImageDrawable(messengerDrawable)
                binding.cellModeBadge.isVisible = true
            } else {
                val iconRes = when (contactAction) {
                    LauncherContactAction.DIAL -> R.drawable.ic_call
                    LauncherContactAction.MESSAGE,
                    LauncherContactAction.SMS -> R.drawable.ic_message
                    LauncherContactAction.PROFILE -> 0
                }
                if (iconRes != 0) {
                    binding.cellModeBadge.setImageResource(iconRes)
                    binding.cellModeBadge.isVisible = true
                } else {
                    binding.cellModeBadge.isVisible = false
                }
            }
        }
    }

    @StringRes
    private fun modeLabelRes(mode: LauncherResourceMode): Int = when (mode) {
        LauncherResourceMode.BROWSE -> R.string.launcher_home_mode_browse
        LauncherResourceMode.SLIDESHOW -> R.string.launcher_home_mode_slideshow
        LauncherResourceMode.PLAY -> R.string.launcher_home_mode_play
    }

    @StringRes
    private fun contactActionLabelRes(action: LauncherContactAction): Int? = when (action) {
        LauncherContactAction.DIAL -> R.string.launcher_home_contact_action_call
        LauncherContactAction.MESSAGE,
        LauncherContactAction.SMS -> R.string.launcher_home_contact_action_message
        LauncherContactAction.PROFILE -> null
    }

    companion object {
        private const val FULL_ALPHA = 1.0f

        /** Public because the gadget path dims an unknown-key cell the same way; one value, one meaning. */
        const val UNAVAILABLE_ALPHA = 0.45f

        /** Room to grow while editing - the desktop scrolls, so this is not a ceiling. */
        private const val SPARE_EDIT_ROWS = 2

        /** S4475: granularity of the section title's autosize range, one sp keeps the step list short. */
        private const val TITLE_AUTOSIZE_STEP_SP = 1

        /** S1904: mirrors `AppSettings.launcherWidgetBackdropAlpha`, the value the desktop actually renders. */
        private const val DEFAULT_GADGET_BACKDROP_ALPHA = AppSettings.DEFAULT_LAUNCHER_WIDGET_BACKDROP_ALPHA

        /** S1904: a fully opaque alpha channel, the scale [applyGadgetBackdrop] maps the setting onto. */
        private const val OPAQUE_ALPHA = 255

        /** S5320: subtle outline scaling for resting gadget cards so edges read over light wallpaper. */
        private const val REST_STROKE_ALPHA_SCALE = 0.5f
        private const val MIN_REST_STROKE_ALPHA = 38

        /** A 2x2 gadget is the largest footprint, so it covers at most this many squares - a capacity hint. */
        private const val MAX_FOOTPRINT_SQUARES = 4

        /** Packs (row, col) into one Long key; a desktop never approaches 2^20 columns. */
        private const val KEY_SHIFT = 20

        /** S1176: how many leading words of a name become initials. */
        private const val MONOGRAM_LETTERS = 2

        private const val SINGLE_WORD_MAX_LINES = 1

        /** Prevents single-word captions from breaking mid-word onto a second line. */
        fun resolveCaptionMaxLines(label: CharSequence, specMaxLines: Int): Int {
            val trimmed = label.trim()
            return if (trimmed.isNotEmpty() && trimmed.none { it.isWhitespace() }) {
                SINGLE_WORD_MAX_LINES
            } else {
                specMaxLines
            }
        }

        private val WHITESPACE = Regex("\\s+")

        /**
         * Container / on-container pairs from the theme itself, so a monogram is readable in light and
         * dark without anyone maintaining a palette. Four is enough to tell neighbouring cells apart;
         * more would start pairing colours the theme never intended to sit side by side.
         */
        private val MONOGRAM_ROLES = listOf(
            com.google.android.material.R.attr.colorPrimaryContainer to
                com.google.android.material.R.attr.colorOnPrimaryContainer,
            com.google.android.material.R.attr.colorSecondaryContainer to
                com.google.android.material.R.attr.colorOnSecondaryContainer,
            com.google.android.material.R.attr.colorTertiaryContainer to
                com.google.android.material.R.attr.colorOnTertiaryContainer,
            com.google.android.material.R.attr.colorSurfaceVariant to
                com.google.android.material.R.attr.colorOnSurfaceVariant,
        )
    }
}
