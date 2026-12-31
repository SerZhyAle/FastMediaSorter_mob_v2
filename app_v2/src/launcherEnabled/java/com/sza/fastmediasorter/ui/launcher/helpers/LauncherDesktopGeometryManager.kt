package com.sza.fastmediasorter.ui.launcher.helpers

import android.content.res.Configuration
import android.content.res.Resources
import android.view.View
import android.view.ViewGroup
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.model.launcher.LauncherCellUi
import com.sza.fastmediasorter.domain.model.launcher.LauncherOrientation
import com.sza.fastmediasorter.ui.launcher.LauncherHomeViewModel
import com.sza.fastmediasorter.ui.launcher.grid.LauncherCellViewBinder
import com.sza.fastmediasorter.ui.launcher.grid.LauncherDesktopLayout
import com.sza.fastmediasorter.ui.launcher.grid.LauncherGridGeometry
import kotlin.math.roundToInt

/**
 * S1541: the desktop's geometry answers - column count, viewport rows, current orientation - plus the
 * single render path and the first-run seed, extracted from the activity so a grid change no longer
 * means opening it.
 *
 * The last-seen orientation lives here rather than in the activity because every reader of it also
 * reads one of the answers above: splitting the two would let a rotation update one and not the other.
 */
class LauncherDesktopGeometryManager(
    private val resources: Resources,
    private val desktop: LauncherDesktopLayout,
    private val viewport: View,
    private val cellBinder: LauncherCellViewBinder,
    private val viewModel: LauncherHomeViewModel,
) {

    private var lastOrientation: LauncherOrientation = LauncherOrientation.PORTRAIT

    /**
     * S4492: the window width the viewport was last measured at, and the outer width it had then. The
     * pair is what lets [currentColumns] tell a measurement of this configuration from one left over
     * from before a rotation, which would size the new orientation's grid from the old one's width.
     */
    private var measuredAtScreenWidthDp: Int = UNMEASURED
    private var measuredAtScreenHeightDp: Int = UNMEASURED
    private var measuredOuterWidthPx: Int = 0
    private var measuredOuterHeightPx: Int = 0
    private var appliedTaskbarEdge: LauncherTaskbarEdge? = null
    private var measuredAtTaskbarEdge: LauncherTaskbarEdge? = null
    private var renderedTaskbarRows: Int = UNMEASURED
    private var measuredAtTaskbarRows: Int = UNMEASURED

    /**
     * S4492: what the window loses beside the viewport - a side taskbar, the system bar insets. It does
     * not change with rotation, so it stands in for the measurement until the new layout pass lands.
     */
    private var chromeWidthDp: Float = 0f

    private var pendingSeed: Boolean = false
    private val checkMeasuredSeedRunnable = Runnable { dispatchMeasuredSeedOrScheduleFallback() }
    private val fallbackSeedRunnable = Runnable { runFallbackSeedIfPending() }

    private val viewportLayoutListener = View.OnLayoutChangeListener {
            _,
            left,
            top,
            right,
            bottom,
            oldLeft,
            oldTop,
            oldRight,
            oldBottom,
        ->
        val width = right - left
        val height = bottom - top
        val hasPositiveSize = width > 0 && height > 0
        val measurementMatchesCurrentPass =
            measuredAtScreenWidthDp == resources.configuration.screenWidthDp &&
                measuredAtScreenHeightDp == resources.configuration.screenHeightDp &&
                measuredAtTaskbarEdge == appliedTaskbarEdge &&
                measuredAtTaskbarRows == renderedTaskbarRows
        val changedOrStale = width != oldRight - oldLeft || height != oldBottom - oldTop ||
            !measurementMatchesCurrentPass
        if (hasPositiveSize && changedOrStale) {
            recordMeasurement(width, height)
            // Posted: this runs inside a layout pass, and the re-render it triggers requests another.
            viewport.post { onMeasuredLayout() }
        }
    }

    init {
        if (viewport.width > 0 && viewport.height > 0) {
            recordMeasurement(viewport.width, viewport.height)
        }
        viewport.addOnLayoutChangeListener(viewportLayoutListener)
    }

    /** Detaches the viewport listener and pending seed callbacks; called once on view destruction. */
    fun release() {
        viewport.removeOnLayoutChangeListener(viewportLayoutListener)
        viewport.removeCallbacks(checkMeasuredSeedRunnable)
        viewport.removeCallbacks(fallbackSeedRunnable)
    }

    /**
     * FMSAND-6142: tracks the taskbar edge whose constraints were just applied to the host root.
     * Changing edges invalidates the previous measurement until the viewport lays out again.
     */
    fun onTaskbarEdgeApplied(edge: LauncherTaskbarEdge) {
        val changed = appliedTaskbarEdge != edge
        appliedTaskbarEdge = edge
        if (changed) {
            measuredAtTaskbarEdge = null
            viewport.requestLayout()
        }
    }

    /**
     * The bar is inflated one row tall and takes the stored row count from its own settings flow, which
     * can arrive after the seed is ready to run. A viewport measured in between is taller than the
     * desktop's real one, and a seed from it folds other sections than the reset preview showed.
     */
    fun onTaskbarRowsRendered(rows: Int) {
        if (renderedTaskbarRows == rows) return
        renderedTaskbarRows = rows
        measuredAtTaskbarRows = UNMEASURED
        viewport.requestLayout()
    }

    /** FMSAND-6142: re-evaluates grid geometry and pending seed once persisted settings arrive. */
    fun onSettingsLoaded() {
        onMeasuredLayout()
    }

    private fun onMeasuredLayout() {
        applyGridGeometry()
        if (pendingSeed && isMeasuredForCurrentConfiguration()) {
            viewport.removeCallbacks(checkMeasuredSeedRunnable)
            viewport.removeCallbacks(fallbackSeedRunnable)
            pendingSeed = false
            dispatchMeasuredSeed()
        }
    }

    /**
     * Rotation and density changes re-resolve the column count and re-place every cell. Rebinding IS
     * the re-layout here, so there is no bound state that can go stale behind a changed column count -
     * the trap the RecyclerView renderer had, where requestLayout() never re-ran a bind (ADR-9).
     *
     * S2685: the render is skipped while the cells on hand belong to the orientation just left.
     * [LauncherHomeViewModel.cells] is the orientation flat-mapped onto a repository query, so right
     * after [LauncherHomeViewModel.setOrientation] the resolved list is still the previous
     * orientation's seating - rendering it now tears down every cell view, reinflates the lot at the
     * new column count, and draws a frame whose seating belongs to the other orientation, only to be
     * replaced when the query answers. Skipping cannot strand the desktop at the old geometry: a real
     * orientation change re-runs the query, its cells carry the new orientation and so cannot equal
     * the previous list, and the collector on that emission renders.
     */
    fun applyGridGeometry() {
        val orientation = currentOrientation()
        val columns = currentColumns()
        applyViewportBottomPadding(viewModel.editMode.value)
        viewModel.setOrientation(orientation)
        if (cellsMatchOrientation(viewModel.cells.value, orientation)) {
            renderDesktop()
        }
        // S4492: an estimate made before this configuration's layout pass is never written - a persisted
        // change reflows every section, so a transient count would reflow the desktop twice.
        if (isMeasuredForCurrentConfiguration()) {
            viewModel.persistColumns(orientation, columns)
        }
    }

    /**
     * Single desktop render path. All three triggers - cells changing, edit mode toggling, and a grid
     * re-derive on rotation/density - funnel here so edit mode is never dropped by one of them binding
     * without it. The binder's own (cells, columns, editMode) guard makes redundant calls free.
     */
    fun renderDesktop(screenIndex: Int = 0) {
        val screenCount = viewModel.launcherDesktopSettings.value.launcherScreenCount
        val allCells = viewModel.cells.value
        val screenCells = if (screenCount > 1) {
            allCells.filter { it.cell.screenIndex == screenIndex }
        } else {
            allCells
        }
        // S5193: part of the binder's render key, so a density change resizes the edit controls.
        cellBinder.compactEditTargets =
            LauncherGridGeometry.usesCompactEditTargets(viewModel.densityFactor.value)
        cellBinder.cellLook = viewModel.cellLook.value
        cellBinder.bind(
            desktop,
            screenCells,
            currentColumns(),
            viewModel.editMode.value,
            currentViewportRows(),
            // S2317: the targets folded on the cells actually being drawn. The whole set would fold a
            // header on this screen because its twin on another screen is shut.
            viewModel.sections.collapsedTargetsFor(screenCells),
            viewModel.widgetBackdropAlpha.value,
        )
        applyViewportBottomPadding(viewModel.editMode.value)
    }

    /**
     * S4492: counted from the width the desktop is drawn in, not the window's. [LauncherDesktopLayout]
     * divides only the viewport beside the taskbar by this count, so a count taken from the window gave
     * a side taskbar's desktop cells a quarter smaller than the density factor promises.
     */
    fun currentColumns(): Int = LauncherGridGeometry.columns(
        availableWidthDp = contentWidthDp(),
        densityFactor = viewModel.densityFactor.value,
    )

    private fun contentWidthDp(): Float {
        val density = resources.displayMetrics.density
        return viewportContentWidthDp(
            screenWidthDp = resources.configuration.screenWidthDp,
            measuredOuterWidthPx = measuredOuterWidthPx.takeIf { isMeasuredForCurrentConfiguration() },
            chromeWidthDp = chromeWidthDp,
            paddingPx = viewport.paddingStart + viewport.paddingEnd,
            density = density,
        )
    }

    private fun contentHeightDp(): Float = viewportContentHeightDp(
        measuredOuterHeightPx = measuredOuterHeightPx.takeIf { isMeasuredForCurrentConfiguration() },
        verticalPaddingPx = viewport.paddingTop + viewport.paddingBottom,
        density = resources.displayMetrics.density,
    )

    /**
     * Outside edit mode, clips the scroll viewport to whole grid rows so the initial un-scrolled
     * view never slices a bottom row's label across the page-dot boundary.
     */
    fun applyViewportBottomPadding(editMode: Boolean) {
        if (viewport is ViewGroup) {
            viewport.clipToPadding = !editMode
        }
        val bottomPadding = if (editMode) {
            resources.getDimensionPixelSize(R.dimen.launcher_edit_grid_bottom_padding)
        } else {
            val outerHeightPx = measuredOuterHeightPx.takeIf { isMeasuredForCurrentConfiguration() }
                ?: viewport.height
            val outerWidthPx = measuredOuterWidthPx.takeIf { isMeasuredForCurrentConfiguration() }
                ?: viewport.width
            val contentWidthPx = outerWidthPx - viewport.paddingStart - viewport.paddingEnd
            val cellSizePx = LauncherGridGeometry.cellSizePx(contentWidthPx, currentColumns())
            desktop.wholeVisibleBottomPaddingPx(outerHeightPx - viewport.paddingTop, cellSizePx)
        }
        if (viewport.paddingBottom != bottomPadding) {
            viewport.setPaddingRelative(
                viewport.paddingStart,
                viewport.paddingTop,
                viewport.paddingEnd,
                bottomPadding,
            )
        }
    }

    /**
     * Reserves the page-dot strip height before the first multi-screen seed reveals it, so
     * bottom-row shortcut captions are not clipped once the indicator appears below the grid.
     */
    private fun seedContentHeightDp(): Float {
        val rawHeightDp = viewportContentHeightDp(
            measuredOuterHeightPx = measuredOuterHeightPx.takeIf { isMeasuredForCurrentConfiguration() },
            verticalPaddingPx = viewport.paddingTop,
            density = resources.displayMetrics.density,
        )
        if (viewModel.launcherDesktopSettings.value.launcherScreenCount > 1) return rawHeightDp
        val chrome = LauncherGridGeometry.chromeMetricsDp(
            windowWidthDp = resources.configuration.screenWidthDp.toFloat(),
            densityFactor = viewModel.densityFactor.value,
            strongFocusFrame = viewModel.cellLook.value.strongFocusFrame,
        )
        return (rawHeightDp - chrome.pageDotSizeDp - PAGE_INDICATOR_VERTICAL_PADDING_DP).coerceAtLeast(0f)
    }

    private fun isMeasuredForCurrentConfiguration(): Boolean = isMeasuredForConfigurationAndEdge(
        measuredScreenWidthDp = measuredAtScreenWidthDp,
        measuredScreenHeightDp = measuredAtScreenHeightDp,
        currentScreenWidthDp = resources.configuration.screenWidthDp,
        currentScreenHeightDp = resources.configuration.screenHeightDp,
        measuredOuterWidthPx = measuredOuterWidthPx,
        measuredOuterHeightPx = measuredOuterHeightPx,
        appliedTaskbarEdge = appliedTaskbarEdge,
        measuredAtTaskbarEdge = measuredAtTaskbarEdge,
        expectedTaskbarEdge = viewModel.expectedTaskbarEdge(currentOrientation()),
    ) && isMeasuredAtTaskbarRows(renderedTaskbarRows, measuredAtTaskbarRows, viewModel.expectedTaskbarRows())

    private fun recordMeasurement(outerWidthPx: Int, outerHeightPx: Int) {
        val screenWidthDp = resources.configuration.screenWidthDp
        val screenHeightDp = resources.configuration.screenHeightDp
        measuredAtScreenWidthDp = screenWidthDp
        measuredAtScreenHeightDp = screenHeightDp
        measuredOuterWidthPx = outerWidthPx
        measuredOuterHeightPx = outerHeightPx
        measuredAtTaskbarEdge = appliedTaskbarEdge
        measuredAtTaskbarRows = renderedTaskbarRows
        chromeWidthDp = (screenWidthDp - outerWidthPx / resources.displayMetrics.density).coerceAtLeast(0f)
    }

    /**
     * S1288: how many rows the visible desktop covers, so edit mode can fill it with empty slots.
     *
     * The scroll container is asked first because it is the exact answer - it already accounts for
     * insets, its own padding and whatever the taskbar leaves. Before the first layout pass it has no
     * size yet, and a rotation while editing rebinds in precisely that state, so the fallback derives
     * the same figure from the configuration - the source the column count above already trusts -
     * minus the taskbar the container stops above.
     */
    fun currentViewportRows(): Int {
        val density = resources.displayMetrics.density
        val widthPx = if (viewport.width > 0) {
            viewport.width
        } else {
            (resources.configuration.screenWidthDp * density).toInt()
        }
        val heightPx = if (viewport.height > 0) {
            if (viewModel.editMode.value) {
                viewport.height
            } else {
                (viewport.height - viewport.paddingTop - viewport.paddingBottom).coerceAtLeast(0)
            }
        } else {
            (resources.configuration.screenHeightDp * density).toInt() -
                resources.getDimensionPixelSize(R.dimen.launcher_taskbar_height)
        }
        val contentWidthPx = widthPx - viewport.paddingStart - viewport.paddingEnd
        return LauncherGridGeometry.rowsForViewport(
            availableHeightPx = heightPx,
            cellSizePx = LauncherGridGeometry.cellSizePx(contentWidthPx, currentColumns()),
        )
    }

    fun currentOrientation(): LauncherOrientation =
        if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) {
            LauncherOrientation.LANDSCAPE
        } else {
            LauncherOrientation.PORTRAIT
        }

    /**
     * FMSAND-5682: seeds the current orientation once its viewport width and height are measured,
     * falling back to the unmeasured screen-class seed only if measurement does not arrive.
     */
    fun seedDesktopIfNeeded() {
        pendingSeed = true
        viewport.removeCallbacks(checkMeasuredSeedRunnable)
        viewport.removeCallbacks(fallbackSeedRunnable)
        viewport.post(checkMeasuredSeedRunnable)
    }

    private fun dispatchMeasuredSeedOrScheduleFallback() {
        if (!pendingSeed) return
        if (isMeasuredForCurrentConfiguration()) {
            pendingSeed = false
            dispatchMeasuredSeed()
        } else {
            viewport.postDelayed(fallbackSeedRunnable, FALLBACK_SEED_DELAY_MS)
        }
    }

    private fun dispatchMeasuredSeed() {
        viewModel.seedOrientationIfNeeded(
            orientation = currentOrientation(),
            contentWidthDp = contentWidthDp(),
            contentHeightDp = seedContentHeightDp(),
        )
    }

    private fun runFallbackSeedIfPending() {
        if (!pendingSeed) return
        pendingSeed = false
        if (isMeasuredForCurrentConfiguration()) {
            dispatchMeasuredSeed()
            return
        }
        val config = resources.configuration
        // S4492: the other axis loses the same chrome beside the viewport, so it is subtracted from both.
        val widthDp = contentWidthDp()
        val lostDp = config.screenWidthDp - widthDp
        viewModel.seedDesktopIfNeeded(
            widthDp = widthDp,
            heightDp = config.screenHeightDp - lostDp,
            startedPortrait = currentOrientation() == LauncherOrientation.PORTRAIT,
        )
    }

    /** Records the orientation the desktop was last laid out for, without reporting a change. */
    fun syncOrientation() {
        lastOrientation = currentOrientation()
    }

    /**
     * True exactly once per rotation: the caller re-lays out edit mode on a true change, and a second
     * configuration callback for the same orientation must not repeat that work.
     */
    fun consumeOrientationChange(): Boolean {
        val now = currentOrientation()
        if (now == lastOrientation) {
            return false
        }
        lastOrientation = now
        return true
    }

    companion object {
        private const val UNMEASURED = -1
        private const val FALLBACK_SEED_DELAY_MS = 350L
        private const val PAGE_INDICATOR_VERTICAL_PADDING_DP = 8f

        /**
         * FMSAND-6142: true only when persisted settings have loaded, the viewport was measured at
         * the current configuration dp size, and both the applied and measured taskbar edges match
         * the edge expected for the current orientation.
         */
        @Suppress("LongParameterList")
        fun isMeasuredForConfigurationAndEdge(
            measuredScreenWidthDp: Int,
            measuredScreenHeightDp: Int,
            currentScreenWidthDp: Int,
            currentScreenHeightDp: Int,
            measuredOuterWidthPx: Int,
            measuredOuterHeightPx: Int,
            appliedTaskbarEdge: LauncherTaskbarEdge?,
            measuredAtTaskbarEdge: LauncherTaskbarEdge?,
            expectedTaskbarEdge: LauncherTaskbarEdge?,
        ): Boolean = expectedTaskbarEdge != null &&
            measuredScreenWidthDp == currentScreenWidthDp &&
            measuredScreenHeightDp == currentScreenHeightDp &&
            measuredOuterWidthPx > 0 &&
            measuredOuterHeightPx > 0 &&
            appliedTaskbarEdge == expectedTaskbarEdge &&
            measuredAtTaskbarEdge == expectedTaskbarEdge

        /** True only when the bar carries the stored row count and the viewport was measured beside it. */
        fun isMeasuredAtTaskbarRows(renderedRows: Int, measuredAtRows: Int, expectedRows: Int?): Boolean =
            expectedRows != null && renderedRows == expectedRows && measuredAtRows == expectedRows

        /**
         * S4492: the width, in dp, the desktop's columns divide. A viewport measured at the current window
         * width answers exactly; without one, the window width minus the chrome last seen beside the
         * viewport stands in, and the viewport's own padding comes off either way.
         */
        fun viewportContentWidthDp(
            screenWidthDp: Int,
            measuredOuterWidthPx: Int?,
            chromeWidthDp: Float,
            paddingPx: Int,
            density: Float,
        ): Float {
            val safeDensity = density.takeIf { it > 0f } ?: 1f
            val outerDp = measuredOuterWidthPx?.let { it / safeDensity } ?: (screenWidthDp - chromeWidthDp)
            return (outerDp - paddingPx / safeDensity).coerceAtLeast(0f)
        }

        /** FMSAND-5682: measured viewport height in dp after subtracting its vertical padding. */
        fun viewportContentHeightDp(
            measuredOuterHeightPx: Int?,
            verticalPaddingPx: Int,
            density: Float,
        ): Float {
            val outerPx = measuredOuterHeightPx ?: return 0f
            val safeDensity = density.takeIf { it > 0f } ?: 1f
            return ((outerPx - verticalPaddingPx) / safeDensity).coerceAtLeast(0f)
        }

        /**
         * Bottom padding in px that snaps the non-editing desktop scroll viewport to whole grid
         * rows so an un-scrolled screen never crops a bottom row's label vertically.
         */
        fun wholeRowBottomPaddingPx(viewportHeightPx: Int, cellSizePx: Int): Int {
            val wholeRows = if (viewportHeightPx > 0 && cellSizePx > 0) viewportHeightPx / cellSizePx else 0
            return if (wholeRows > 0) viewportHeightPx - wholeRows * cellSizePx else 0
        }

        /** Snaps a resting scroll offset to the nearest whole grid row within [0, maxScrollY]. */
        fun snapScrollYToRow(scrollY: Int, cellSizePx: Int, maxScrollY: Int): Int {
            if (cellSizePx <= 0 || maxScrollY <= 0) return 0
            val clamped = scrollY.coerceIn(0, maxScrollY)
            val snapped = (clamped.toFloat() / cellSizePx).roundToInt() * cellSizePx
            return snapped.coerceIn(0, maxScrollY)
        }

        /**
         * S2685: whether [cells] were resolved for [orientation]. The first cell answers for the whole
         * list because the desktop is resolved one orientation at a time, so a resolved list is
         * homogeneous by construction. An empty list names no orientation and inflates nothing, so it
         * matches anything rather than blocking the render that would draw an empty desktop.
         */
        fun cellsMatchOrientation(
            cells: List<LauncherCellUi>,
            orientation: LauncherOrientation,
        ): Boolean {
            val first = cells.firstOrNull() ?: return true
            return first.cell.orientation == orientation
        }
    }
}
