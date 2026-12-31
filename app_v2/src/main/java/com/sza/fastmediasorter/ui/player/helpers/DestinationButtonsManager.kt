package com.sza.fastmediasorter.ui.player

import android.graphics.Color
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.widget.TooltipCompat
import androidx.core.content.ContextCompat
import androidx.core.view.doOnNextLayout
import androidx.core.view.isVisible
import androidx.core.widget.TextViewCompat
import androidx.lifecycle.LifecycleCoroutineScope
import com.google.android.material.button.MaterialButton
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.util.errorUnlessCancellation
import com.sza.fastmediasorter.domain.model.FileOperationType
import com.sza.fastmediasorter.domain.model.MediaResource
import com.sza.fastmediasorter.domain.repository.SettingsRepository
import com.sza.fastmediasorter.domain.usecase.DestinationSlotResolver
import com.sza.fastmediasorter.domain.usecase.GetDestinationsUseCase
import com.sza.fastmediasorter.domain.usecase.SameFolderTransferPolicy
import com.sza.fastmediasorter.ui.player.helpers.PlayerBindingSafeViews
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Manages destination buttons in PlayerActivity:
 * - Populates Copy/Move grids with destination buttons
 * - Calculates button distribution - width-adaptive single row, then lookup fallback
 * - Handles panel collapse/expand toggle
 * - Persists collapsed state to settings
 */
class DestinationButtonsManager(
    private var root: View,
    private val settingsRepository: SettingsRepository,
    private val getDestinationsUseCase: GetDestinationsUseCase,
    private val lifecycleScope: LifecycleCoroutineScope,
    private val callback: DestinationButtonsCallback,
    // True when the user drives the UI with non-touch input (TV remote / D-pad / hardware keyboard) - then slots are numbered.
    private val shouldNumberSlots: () -> Boolean,
    // Glyph of the key bound to a slot command id; null falls back to the position digit in refreshSlotBadges.
    private val slotKeyGlyph: (commandId: String) -> String?
) {
    private val safeViews = PlayerBindingSafeViews(root)

    // Full ordered destination list (current resource included) the slot keys address - MEDIA-VIEWER rule 4.1.
    private var cachedOrderedDestinations: List<MediaResource> = emptyList()

    // Cache settings to avoid repeated reads
    private var cachedCopyCollapsed: Boolean? = null
    private var cachedMoveCollapsed: Boolean? = null
    private var cachedMaxRecipients: Int? = null
    private var cachedPanelContentWidthPx: Int? = null
    private var cachedDestinationCount: Int = 0
    private var isPopulateDeferredUntilLayout = false
    private var wasEditorVisible = false

    private val editorLayoutChangeListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        val inLandscape = isLandscape()
        val textEditContainer = safeViews.findNullable<View>(R.id.textEditContainer)
        val isEditorVisible = textEditContainer?.isVisible == true
        if (inLandscape && isEditorVisible && !wasEditorVisible) {
            wasEditorVisible = true
            if (safeViews.copyToButtonsGrid.isVisible || safeViews.moveToButtonsGrid.isVisible) {
                Timber.d("DestinationButtonsManager: auto-collapsing destination panels in landscape for editor")
                updateCopyPanelVisibility(true)
                updateMovePanelVisibility(true)
            }
        } else if (wasEditorVisible && !isEditorVisible) {
            wasEditorVisible = false
            if (inLandscape) {
                Timber.d("DestinationButtonsManager: restoring destination panels in landscape after editor exit")
                updateCopyPanelVisibility(resolveCollapsed(cachedCopyCollapsed ?: false, compactCopyExpanded))
                updateMovePanelVisibility(resolveCollapsed(cachedMoveCollapsed ?: false, compactMoveExpanded))
            }
        }
    }

    init {
        root.addOnLayoutChangeListener(editorLayoutChangeListener)
    }

    fun detach() {
        root.removeOnLayoutChangeListener(editorLayoutChangeListener)
    }

    /** Re-point this manager at a freshly inflated hierarchy after an orientation rebind. */
    fun rebindRoot(newRoot: View) {
        root.removeOnLayoutChangeListener(editorLayoutChangeListener)
        root = newRoot
        safeViews.rebindRoot(newRoot)
        cachedPanelContentWidthPx = null
        isPopulateDeferredUntilLayout = false
        root.addOnLayoutChangeListener(editorLayoutChangeListener)
    }

    private fun isLandscape(): Boolean =
        root.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE

    // Phone landscape: expanded panels leave about a third of the height for the media.
    private fun isCompactLandscape(): Boolean =
        isLandscape() && root.resources.configuration.screenHeightDp < COMPACT_LANDSCAPE_MAX_HEIGHT_DP

    // Session-only expansion in compact landscape; the stored collapse settings are never written there.
    private var compactCopyExpanded = false
    private var compactMoveExpanded = false

    private fun resolveCollapsed(stored: Boolean, compactExpanded: Boolean): Boolean {
        val inLandscapeEditor = isLandscape() &&
            (safeViews.findNullable<View>(R.id.textEditContainer)?.isVisible == true)
        return when {
            inLandscapeEditor -> true
            isCompactLandscape() -> !compactExpanded
            else -> stored
        }
    }

    interface DestinationButtonsCallback {
        fun onCopyClicked(destination: MediaResource)
        fun onMoveClicked(destination: MediaResource)
        fun onCustomPathPickerRequested(operationType: FileOperationType)
        fun getCurrentResourceId(): Long

        /** Path of the file the panels act on; null when no file is open. Used by the same-folder slot refusal. */
        fun getCurrentFilePath(): String?
        fun onUpdateCommandAvailability()

        /** Check whether destination panels may be shown right now (used to prevent overlay/fullscreen races). */
        fun shouldShowDestinationPanels(): Boolean
    }

    /**
     * Populate destination buttons for Copy/Move panels
     * Excludes current resource, reads collapsed state from settings
     */
    fun populateDestinationButtons() {
        val resourceId = callback.getCurrentResourceId()
        Timber.d("DestinationButtonsManager: populateDestinationButtons() CALLED - resourceId=$resourceId")

        lifecycleScope.launch {
            Timber.d("DestinationButtonsManager: coroutine STARTED for resourceId=$resourceId")
            try {
                val allDestinations = getDestinationsUseCase().first()
                cachedOrderedDestinations = allDestinations
                Timber.d("DestinationButtonsManager: getDestinationsUseCase returned ${allDestinations.size} resources: ${allDestinations.map { "${it.id}:${it.name}" }}")
                val destinations = allDestinations.filter { it.id != resourceId } // Exclude current resource
                Timber.d("DestinationButtonsManager: After filtering (exclude resourceId=$resourceId): ${destinations.size} destinations")

                // Read collapsed state and max recipients from settings (cached)
                if (cachedCopyCollapsed == null || cachedMoveCollapsed == null || cachedMaxRecipients == null) {
                    val settings = settingsRepository.getSettings().first()
                    cachedCopyCollapsed = settings.copyPanelCollapsed
                    cachedMoveCollapsed = settings.movePanelCollapsed
                    cachedMaxRecipients = settings.maxRecipients
                    Timber.d("DestinationButtonsManager: READ and CACHED settings - copyPanelCollapsed=$cachedCopyCollapsed, movePanelCollapsed=$cachedMoveCollapsed, maxRecipients=$cachedMaxRecipients")
                }
                val copyCollapsed = cachedCopyCollapsed!!
                val moveCollapsed = cachedMoveCollapsed!!
                val maxRecipients = cachedMaxRecipients!!

                safeViews.copyToButtonsGrid.removeAllViews()
                safeViews.moveToButtonsGrid.removeAllViews()

                val destinationsList = destinations.take(maxRecipients)
                val count = destinationsList.size
                cachedDestinationCount = count

                val density = root.context.resources.displayMetrics.density
                val measuredPanelContentWidthPx = resolveMeasuredPanelContentWidthPx()
                val availableWidthPx = measuredPanelContentWidthPx ?: run {
                    // S0227 relies on real panel width, but the first populate can race the initial layout.
                    // Build once with display fallback, then repopulate exactly once after the next layout pass.
                    schedulePopulateAfterNextLayout()
                    computeFallbackPanelContentWidthPx()
                }
                if (measuredPanelContentWidthPx != null) {
                    cachedPanelContentWidthPx = measuredPanelContentWidthPx
                }
                val availableWidthDp = availableWidthPx / density

                // Calculate button distribution per specification (V2_Specification-ru.md lines 357-370)
                // Standard: max 5 buttons per row for maxRecipients <= 10
                // Extended: max 10 buttons per row when maxRecipients > 10 (user explicitly increased limit)
                val distribution = if (maxRecipients > 10) {
                    // Extended mode: up to 10 buttons per row, allows 3rd row
                    when {
                        count <= 10 -> listOf(count)  // Single row up to 10 buttons
                        count <= 20 -> {
                            // Two rows, distribute evenly
                            val perRow = kotlin.math.ceil(count.toFloat() / 2).toInt()
                            listOf(perRow, count - perRow)
                        }
                        else -> {
                            // Three or more rows, max 10 per row
                            val numRows = kotlin.math.ceil(count.toFloat() / 10).toInt()
                            val basePerRow = count / numRows
                            val remainder = count % numRows
                            List(numRows) { i -> basePerRow + if (i < remainder) 1 else 0 }
                        }
                    }
                } else {
                    // Standard mode: adaptive check first (S0227), then hardcoded lookup table fallback.
                    // If all buttons fit in one row at the current screen width, collapse to a single row.
                    // Otherwise fall back to the original fixed patterns (no regression on narrow screens).
                    val maxPerRow = computeMaxPerRow(availableWidthDp)
                    if (count > 0 && count <= maxPerRow) {
                        // Width-adaptive single row - saves vertical space on tablets and landscape phones
                        listOf(count)
                    } else {
                        when (count) {
                            1 -> listOf(1)         // 1 row: 1 button (full width)
                            2 -> listOf(2)         // 1 row: 2 buttons (1/2 width each)
                            3 -> listOf(3)         // 1 row: 3 buttons (1/3 width each)
                            4 -> listOf(4)         // 1 row: 4 buttons (1/4 width each)
                            5 -> listOf(5)         // 1 row: 5 buttons (1/5 width each)
                            6 -> listOf(3, 3)      // 2 rows: 3+3 buttons (1/3 width each)
                            7 -> listOf(4, 3)      // 2 rows: 4+3 buttons (1/4 and 1/3 width)
                            8 -> listOf(4, 4)      // 2 rows: 4+4 buttons (1/4 width each)
                            9 -> listOf(5, 4)      // 2 rows: 5+4 buttons (1/5 and 1/4 width)
                            10 -> listOf(5, 5)     // 2 rows: 5+5 buttons (1/5 width each)
                            else -> listOf(5, 5)   // Fallback (shouldn't happen with maxRecipients <= 10)
                        }
                    }
                }

                // Compute font size from actual button width in the first (widest) row (S0227).
                // Distribution may have 1 or 2 rows; the densest row yields the smallest button width.
                // When single-destination Copy/Move panels share one horizontal row, each panel gets half width.
                val buttonsInDensestRow = distribution.maxOrNull() ?: 1
                val singleDestSideBySide =
                    count <= 1 && availableWidthDp >= SINGLE_DEST_SIDE_BY_SIDE_MIN_WIDTH_DP
                val effectivePanelWidthDp =
                    if (singleDestSideBySide) availableWidthDp / 2f else availableWidthDp
                val buttonWidthDp = computeButtonWidthDp(
                    availableWidthDp = effectivePanelWidthDp,
                    buttonsInRow = buttonsInDensestRow,
                    reserveCustomPathButtonWidth = distribution.size == 1
                )
                val fontSizeSp = computeFontSizeSp(buttonWidthDp)

                // Create rows for Copy panel
                var destIndex = 0
                distribution.forEach { rowCount ->
                    if (rowCount > 0) {
                        val rowLayout = createButtonRow()
                        repeat(rowCount) {
                            if (destIndex < destinationsList.size) {
                                val btn = createDestinationButton(
                                    destinationsList[destIndex],
                                    destIndex,
                                    true,
                                    fontSizeSp,
                                    buttonWidthDp
                                )
                                rowLayout.addView(btn)
                                destIndex++
                            }
                        }
                        // Only add row if it has buttons (avoid empty rows)
                        if (rowLayout.childCount > 0) {
                            safeViews.copyToButtonsGrid.addView(rowLayout)
                        }
                    }
                }

                // Create rows for Move panel
                destIndex = 0
                distribution.forEach { rowCount ->
                    if (rowCount > 0) {
                        val rowLayout = createButtonRow()
                        repeat(rowCount) {
                            if (destIndex < destinationsList.size) {
                                val btn = createDestinationButton(
                                    destinationsList[destIndex],
                                    destIndex,
                                    false,
                                    fontSizeSp,
                                    buttonWidthDp
                                )
                                rowLayout.addView(btn)
                                destIndex++
                            }
                        }
                        // Only add row if it has buttons (avoid empty rows)
                        if (rowLayout.childCount > 0) {
                            safeViews.moveToButtonsGrid.addView(rowLayout)
                        }
                    }
                }

                // Append «..» to the last row of Copy grid; create a new row only when grid is empty
                if (safeViews.copyToButtonsGrid.childCount > 0) {
                    val lastRow = safeViews.copyToButtonsGrid.getChildAt(safeViews.copyToButtonsGrid.childCount - 1) as LinearLayout
                    lastRow.addView(createCustomPathButton(isCopy = true))
                } else {
                    val dotDotRow = createButtonRow()
                    dotDotRow.addView(createCustomPathButton(isCopy = true))
                    safeViews.copyToButtonsGrid.addView(dotDotRow)
                }

                // Append «..» to the last row of Move grid; create a new row only when grid is empty
                if (safeViews.moveToButtonsGrid.childCount > 0) {
                    val lastRow = safeViews.moveToButtonsGrid.getChildAt(safeViews.moveToButtonsGrid.childCount - 1) as LinearLayout
                    lastRow.addView(createCustomPathButton(isCopy = false))
                } else {
                    val dotDotRow = createButtonRow()
                    dotDotRow.addView(createCustomPathButton(isCopy = false))
                    safeViews.moveToButtonsGrid.addView(dotDotRow)
                }

                // CRITICAL: Check current state before showing panels.
                // This prevents race conditions when an overlay/fullscreen state changes while buttons are loading.
                val shouldShowPanels = callback.shouldShowDestinationPanels()

                if (!shouldShowPanels) {
                    Timber.d("DestinationButtonsManager: Command panel not visible (fullscreen/PiP?), skipping show")
                    // Keep panels hidden explicitly so hosts whose availability callback is a no-op stay clean.
                    safeViews.copyToPanel.isVisible = false
                    safeViews.moveToPanel.isVisible = false
                } else {
                    // CRITICAL: Show panels EXPLICITLY when destinations exist AND command panel is visible
                    // This fixes race condition where updateCommandAvailability runs before buttons are created
                    Timber.d("DestinationButtonsManager: SHOWING panels - destinationsCount=${destinationsList.size}")
                    safeViews.copyToPanel.isVisible = true
                    safeViews.moveToPanel.isVisible = true

                    // Force layout recalculation to prevent panels from being pushed off-screen
                    root.requestLayout()

                    // Restore collapsed state AFTER showing panels
                    if (!isCompactLandscape()) {
                        compactCopyExpanded = false
                        compactMoveExpanded = false
                    }
                    val effectiveCopy = resolveCollapsed(copyCollapsed, compactCopyExpanded)
                    val effectiveMove = resolveCollapsed(moveCollapsed, compactMoveExpanded)
                    Timber.d(
                        "DestinationButtonsManager: RESTORING panel states - copy=%s, move=%s (compact=%s)",
                        effectiveCopy,
                        effectiveMove,
                        isCompactLandscape()
                    )
                    updateCopyPanelVisibility(effectiveCopy)
                    updateMovePanelVisibility(effectiveMove)
                }

                // Update command availability to refresh panel visibility
                // This may hide moveToPanel if canWrite=false (read-only resource)
                Timber.d("DestinationButtonsManager: Calling onUpdateCommandAvailability callback - copyGrid.childCount=${safeViews.copyToButtonsGrid.childCount}, moveGrid.childCount=${safeViews.moveToButtonsGrid.childCount}")
                callback.onUpdateCommandAvailability()
                refreshSlotBadges()
            } catch (e: Exception) {
                e.errorUnlessCancellation("Failed to load destinations")
                Toast.makeText(root.context, R.string.toast_failed_to_load_destinations, Toast.LENGTH_SHORT).show()
            }
        }
    }

    /**
     * Create horizontal LinearLayout for button row
     */
    private fun createButtonRow(): LinearLayout {
        return LinearLayout(root.context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL // Baseline alignment for buttons in row
        }
    }

    private fun createCustomPathButton(isCopy: Boolean): MaterialButton {
        val context = root.context
        val density = context.resources.displayMetrics.density
        val screenWidthDp = context.resources.displayMetrics.widthPixels / density
        val buttonHeightDp = resolveButtonHeightDp(screenWidthDp, isLandscape())
        val buttonHeight = (buttonHeightDp * density).toInt()
        val cornerRadiusPx = (12 * density).toInt()
        val marginPx = (2 * density).toInt()
        val paddingHPx = (12 * density).toInt()
        val iconSizePx = (CUSTOM_PATH_ICON_DP * density).toInt()
        return MaterialButton(context).apply {
            // Icon-only keeps the 44 dp footprint DOT_DOT_WIDTH_DP reserves; the two dots read as a faint smudge.
            text = ""
            contentDescription = context.getString(R.string.btn_select_folder_description)
            TooltipCompat.setTooltipText(this, contentDescription)
            tag = SlotLabelBase("", contentDescription)
            icon = ContextCompat.getDrawable(context, R.drawable.ic_folder_open)
            iconSize = iconSizePx
            iconTint = android.content.res.ColorStateList.valueOf(Color.WHITE)
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            iconPadding = 0
            cornerRadius = cornerRadiusPx
            backgroundTintList = ContextCompat.getColorStateList(context, R.color.player_custom_path_button)
            minWidth = 0
            minHeight = 0
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                buttonHeight
            ).apply {
                setMargins(marginPx, marginPx, marginPx, marginPx)
            }
            setPadding(paddingHPx, 0, paddingHPx, 0)
            gravity = Gravity.CENTER
            setOnClickListener {
                callback.onCustomPathPickerRequested(
                    if (isCopy) FileOperationType.COPY else FileOperationType.MOVE
                )
            }
        }
    }

    /**
     * Clear cached settings - call when settings change
     */
    fun clearSettingsCache() {
        cachedCopyCollapsed = null
        cachedMoveCollapsed = null
        cachedMaxRecipients = null
        Timber.d("DestinationButtonsManager: Settings cache cleared")
    }

    private fun resolveMeasuredPanelContentWidthPx(): Int? {
        val containerWidthPx = safeViews.bottomPanelsContainer.width
        if (containerWidthPx <= 0) return null
        return (containerWidthPx - safeViews.copyToPanel.paddingLeft - safeViews.copyToPanel.paddingRight)
            .coerceAtLeast(0)
    }

    private fun computeFallbackPanelContentWidthPx(): Int {
        val displayWidthPx = root.context.resources.displayMetrics.widthPixels
        return (displayWidthPx - safeViews.copyToPanel.paddingLeft - safeViews.copyToPanel.paddingRight)
            .coerceAtLeast(0)
    }

    private fun schedulePopulateAfterNextLayout() {
        if (isPopulateDeferredUntilLayout) return

        isPopulateDeferredUntilLayout = true
        safeViews.bottomPanelsContainer.doOnNextLayout {
            isPopulateDeferredUntilLayout = false
            val measuredWidthPx = resolveMeasuredPanelContentWidthPx() ?: return@doOnNextLayout
            if (measuredWidthPx <= 0 || measuredWidthPx == cachedPanelContentWidthPx) {
                return@doOnNextLayout
            }

            cachedPanelContentWidthPx = measuredWidthPx
            Timber.d(
                "DestinationButtonsManager: Rebuilding destination buttons after layout width became available - panelContentWidthPx=$measuredWidthPx"
            )
            populateDestinationButtons()
        }
        safeViews.bottomPanelsContainer.requestLayout()
    }

    /**
     * Create destination button with short name, color, click handler.
     *
     * @param fontSizeSp pre-computed text size from [computeFontSizeSp] - width-adaptive (S0227)
     */
    private fun createDestinationButton(
        destination: MediaResource,
        @Suppress("UNUSED_PARAMETER") index: Int,
        isCopy: Boolean,
        fontSizeSp: Float,
        buttonWidthDp: Float
    ): MaterialButton {
        return MaterialButton(root.context).apply {
            val label = destination.name
            text = label
            ellipsize = TextUtils.TruncateAt.END
            val slot = DestinationSlotResolver.slotOf(destination.id, cachedOrderedDestinations)
            tag = SlotLabelBase(label, label, slot)
            TooltipCompat.setTooltipText(this, label)

            // S0227: auto-size keeps long labels stable, while the computed cap lets wide buttons grow.
            val minAutoSizeSp = SP_MIN.toInt()
            val maxAutoSizeSp = computeAutoSizeMaxSp(fontSizeSp)
            if (maxAutoSizeSp != null) {
                // Android rejects uniform auto-size when the upper bound collapses to the minimum.
                TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
                    this,
                    minAutoSizeSp,
                    maxAutoSizeSp,
                    1,
                    TypedValue.COMPLEX_UNIT_SP
                )
            }
            textSize = SP_MIN

            // Calculate brightness to determine text color
            val color = destination.destinationColor
            val r = Color.red(color)
            val g = Color.green(color)
            val b = Color.blue(color)
            val brightness = kotlin.math.sqrt(
                0.299 * r * r +
                0.587 * g * g +
                0.114 * b * b
            )
            setTextColor(if (brightness > 130) Color.BLACK else Color.WHITE)

            // Set button color from destination
            setBackgroundColor(destination.destinationColor)

            val density = resources.displayMetrics.density
            val screenWidthDp = resources.displayMetrics.widthPixels / density
            val buttonHeightDp = resolveButtonHeightDp(screenWidthDp, isLandscape())
            val buttonHeight = (buttonHeightDp * density).toInt()
            val cornerRadius = (12 * density).toInt() // Rounded corners
            val marginPx = (2 * density).toInt() // Scale margins with density

            shapeAppearanceModel = shapeAppearanceModel.toBuilder()
                .setAllCornerSizes(cornerRadius.toFloat())
                .build()

            minWidth = 0 // Allow shrinking
            minHeight = 0 // Allow vertical shrinking

            val paddingHPx = (BUTTON_PADDING_H_DP * density).toInt()
            val paddingVPx = (BUTTON_PADDING_V_DP * density).toInt()
            setPadding(paddingHPx, paddingVPx, paddingHPx, paddingVPx)

            val cappedWidthDp = computeCappedButtonWidthDp(buttonWidthDp)
            layoutParams = if (cappedWidthDp != null) {
                LinearLayout.LayoutParams(
                    (cappedWidthDp * density).toInt(),
                    buttonHeight
                )
            } else {
                LinearLayout.LayoutParams(
                    0,
                    buttonHeight,
                    1f // Equal weight for all buttons in row
                )
            }.apply {
                setMargins(marginPx, marginPx, marginPx, marginPx)
                gravity = Gravity.CENTER_VERTICAL // Align buttons vertically
            }

            // Center text and allow wrapping
            gravity = Gravity.CENTER
            maxLines = 2
            isSingleLine = false

            setOnClickListener {
                Timber.d("DestinationButtonsManager: Destination button clicked - ${destination.name}, isCopy=$isCopy")
                if (isCopy) {
                    callback.onCopyClicked(destination)
                } else {
                    callback.onMoveClicked(destination)
                }
            }
        }
    }

    /**
     * Toggle Copy to panel collapsed/expanded state
     */
    fun toggleCopyPanel() {
        if (isCompactLandscape()) {
            setCompactCopyExpanded(!safeViews.copyToButtonsGrid.isVisible)
            return
        }
        lifecycleScope.launch {
            var newCollapsedState = false
            settingsRepository.updateSettings { current ->
                newCollapsedState = !current.copyPanelCollapsed
                // S0613: update the cache BEFORE the Room write. updateSettings() emits on the settings
                // Flow, which re-triggers populateDestinationButtons() on another coroutine; if the cache
                // still held the pre-toggle value, that repopulate would revert the panel to the stale state.
                cachedCopyCollapsed = newCollapsedState
                current.copy(copyPanelCollapsed = newCollapsedState)
            }

            updateCopyPanelVisibility(newCollapsedState)
        }
    }

    fun setCopyPanelExpanded(expanded: Boolean) {
        if (isCompactLandscape()) {
            setCompactCopyExpanded(expanded)
            return
        }
        lifecycleScope.launch {
            val newCollapsedState = !expanded

            // S0613: cache before the Room write (see toggleCopyPanel) to avoid a stale repopulate.
            cachedCopyCollapsed = newCollapsedState
            settingsRepository.updateSettings { it.copy(copyPanelCollapsed = newCollapsedState) }
            updateCopyPanelVisibility(newCollapsedState)
        }
    }

    /**
     * Toggle Move to panel collapsed/expanded state
     */
    fun toggleMovePanel() {
        if (isCompactLandscape()) {
            setCompactMoveExpanded(!safeViews.moveToButtonsGrid.isVisible)
            return
        }
        lifecycleScope.launch {
            var newCollapsedState = false
            settingsRepository.updateSettings { current ->
                newCollapsedState = !current.movePanelCollapsed
                // S0613: cache before the Room write (see toggleCopyPanel) to avoid a stale repopulate.
                cachedMoveCollapsed = newCollapsedState
                current.copy(movePanelCollapsed = newCollapsedState)
            }

            updateMovePanelVisibility(newCollapsedState)
        }
    }

    fun setMovePanelExpanded(expanded: Boolean) {
        if (isCompactLandscape()) {
            setCompactMoveExpanded(expanded)
            return
        }
        lifecycleScope.launch {
            val newCollapsedState = !expanded

            // S0613: cache before the Room write (see toggleCopyPanel) to avoid a stale repopulate.
            cachedMoveCollapsed = newCollapsedState
            settingsRepository.updateSettings { it.copy(movePanelCollapsed = newCollapsedState) }
            updateMovePanelVisibility(newCollapsedState)
        }
    }

    private fun setCompactCopyExpanded(expanded: Boolean) {
        compactCopyExpanded = expanded
        updateCopyPanelVisibility(!expanded)
    }

    private fun setCompactMoveExpanded(expanded: Boolean) {
        compactMoveExpanded = expanded
        updateMovePanelVisibility(!expanded)
    }

    /**
     * S0920: bind the Copy/Move section-header taps to the panel expand/collapse actions.
     * Standalone hosts have no CommandPanelController (the in-app path that normally wires this),
     * so without this call a header tap only rotates the chevron and never toggles the buttons grid.
     * Idempotent - safe to call once per host during setup.
     */
    fun bindHeaderToggles() {
        safeViews.copyToPanelHeader.setOnExpandedChangeListener { expanded ->
            setCopyPanelExpanded(expanded)
        }
        safeViews.moveToPanelHeader.setOnExpandedChangeListener { expanded ->
            setMovePanelExpanded(expanded)
        }
    }

    /**
     * Update Copy to panel buttons visibility and keep the header prefix in sync.
     */
    private fun updateCopyPanelVisibility(collapsed: Boolean) {
        safeViews.copyToButtonsGrid.isVisible = !collapsed
        safeViews.copyToPanelHeader.setExpanded(!collapsed, notify = false)
        updateContainerOrientation()
        refreshSlotBadges()
    }

    /**
     * Update Move to panel buttons visibility and keep the header prefix in sync.
     */
    private fun updateMovePanelVisibility(collapsed: Boolean) {
        safeViews.moveToButtonsGrid.isVisible = !collapsed
        safeViews.moveToPanelHeader.setExpanded(!collapsed, notify = false)
        updateContainerOrientation()
        refreshSlotBadges()
    }

    /**
     * Switch bottomPanelsContainer between horizontal (both collapsed) and vertical layouts.
     * When both panels are visible and both are collapsed, they share one row (50/50).
     * In any other state each panel takes full width on its own row.
     */
    private fun updateContainerOrientation() {
        val copyVisible = safeViews.copyToPanel.isVisible
        val moveVisible = safeViews.moveToPanel.isVisible
        val copyCollapsed = !safeViews.copyToButtonsGrid.isVisible
        val moveCollapsed = !safeViews.moveToButtonsGrid.isVisible

        val density = root.context.resources.displayMetrics.density
        val availableWidthPx = cachedPanelContentWidthPx ?: computeFallbackPanelContentWidthPx()
        val availableWidthDp = availableWidthPx / density
        val sideBySide = shouldPlacePanelsSideBySide(
            copyVisible = copyVisible,
            moveVisible = moveVisible,
            copyCollapsed = copyCollapsed,
            moveCollapsed = moveCollapsed,
            destinationCount = cachedDestinationCount,
            availableWidthDp = availableWidthDp
        )

        safeViews.bottomPanelsContainer.orientation =
            if (sideBySide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL

        listOf(safeViews.copyToPanel, safeViews.moveToPanel).forEach { panel ->
            val lp = panel.layoutParams as LinearLayout.LayoutParams
            if (sideBySide) {
                lp.width = 0
                lp.weight = 1f
            } else {
                lp.width = ViewGroup.LayoutParams.MATCH_PARENT
                lp.weight = 0f
            }
            panel.layoutParams = lp
        }
    }

    /**
     * MEDIA-VIEWER rule 4.2: move the current file to global destination slot [slot] (digit keys). A slot
     * names the same destination whichever panel is open or resource is open. The current resource itself
     * and a slot folder that holds the current file are refused with an explanation (rule 4.4). An empty
     * slot is a silent no-op returning false.
     */
    fun moveToSlot(slot: Int): Boolean = transferToSlot(slot, isCopy = false)

    /** Copy variant of [moveToSlot], bound to the Shift+digit keys. */
    fun copyToSlot(slot: Int): Boolean = transferToSlot(slot, isCopy = true)

    private fun transferToSlot(slot: Int, isCopy: Boolean): Boolean {
        val destination = DestinationSlotResolver.destinationFor(slot, cachedOrderedDestinations) ?: return false
        val path = callback.getCurrentFilePath()
        val hitsOwnResource = path != null && destination.id == callback.getCurrentResourceId()
        val hitsOwnFolder = path != null && SameFolderTransferPolicy.isSameFolder(path, destination.path)
        if (hitsOwnResource || hitsOwnFolder) {
            Toast.makeText(root.context, R.string.msg_transfer_same_folder_refused, Toast.LENGTH_LONG).show()
        } else if (isCopy) {
            callback.onCopyClicked(destination)
        } else {
            callback.onMoveClicked(destination)
        }
        return true
    }

    /** Buttons of all addressable groups in one continuous visual order: Copy first, then Move (each only when shown, expanded, non-empty). */
    private fun addressableButtons(): List<MaterialButton> = buildList {
        if (isAddressable(safeViews.copyToPanel, safeViews.copyToButtonsGrid)) addAll(flattenButtons(safeViews.copyToButtonsGrid))
        if (isAddressable(safeViews.moveToPanel, safeViews.moveToButtonsGrid)) addAll(flattenButtons(safeViews.moveToButtonsGrid))
    }

    private fun isAddressable(panel: ViewGroup, grid: ViewGroup): Boolean =
        panel.isVisible && grid.isVisible && grid.childCount > 0

    /** Destination buttons in visual order (rows top-to-bottom, buttons left-to-right), including the trailing «..» button. */
    private fun flattenButtons(grid: ViewGroup): List<MaterialButton> =
        (0 until grid.childCount).flatMap { i ->
            when (val child = grid.getChildAt(i)) {
                is MaterialButton -> listOf(child)
                is ViewGroup -> (0 until child.childCount).mapNotNull { child.getChildAt(it) as? MaterialButton }
                else -> emptyList()
            }
        }

    /**
     * Original button label/description plus its global destination slot (null on non-destination buttons),
     * stashed in the button tag so badges can be applied and cleared idempotently.
     */
    private data class SlotLabelBase(val text: CharSequence, val description: CharSequence?, val slot: Int? = null)

    /**
     * Number the addressable groups when non-touch input is active (TV remote / D-pad / keyboard); clear all badges otherwise.
     * Each button shows the key bound to its own global slot (MEDIA-VIEWER rule 4.2): Move buttons read
     * `sorting.op_slot_<slot>`, Copy buttons `sorting.copy_slot_<slot>` with the arrow badge; the position
     * digit is the fallback. A button past slot 10 or in a collapsed group carries no badge.
     */
    fun refreshSlotBadges() {
        val numberable = if (shouldNumberSlots()) addressableButtons().toSet() else emptySet()
        listOf(safeViews.copyToButtonsGrid to true, safeViews.moveToButtonsGrid to false).forEach { (grid, isCopy) ->
            flattenButtons(grid).forEach { button ->
                val slot = (button.tag as? SlotLabelBase)?.slot
                val badge = if (button in numberable) slot?.let { slotBadge(it, isCopy) } else null
                applyBadge(button, badge)
            }
        }
    }

    /**
     * Badge of one slot: the bound key of its command, the position digit as fallback. Copy shows the arrow
     * in front of the bare key only to stay short on the button; the full key name ("Shift+1") goes to the
     * description and tooltip, so the arrow is explained wherever space allows.
     *
     * Returns (glyph, keyName): the compact on-button hint and the full key name spoken and shown on long-press.
     */
    private fun slotBadge(slot: Int, isCopy: Boolean): Pair<String, String>? {
        val commandId = if (isCopy) "sorting.copy_slot_$slot" else "sorting.op_slot_$slot"
        val bound = slotKeyGlyph(commandId)
        val bareKey = if (isCopy) bound?.substringAfterLast('+') else bound
        val key = bareKey ?: positionDigit(slot)
        return when {
            key == null -> null
            isCopy -> "⇧$key" to (bound ?: "Shift+$key")
            else -> key to key
        }
    }

    // The separator keeps a key digit from reading as part of the folder name ("1 Downloads" vs a folder named so).
    private fun applyBadge(button: MaterialButton, badge: Pair<String, String>?) {
        val base = button.tag as? SlotLabelBase ?: return
        if (badge != null) {
            val (glyph, keyName) = badge
            button.text = "$glyph $BADGE_SEPARATOR ${base.text}"
            button.contentDescription = "$keyName $BADGE_SEPARATOR ${base.description ?: base.text}"
        } else {
            button.text = base.text
            button.contentDescription = base.description
        }
        TooltipCompat.setTooltipText(button, button.contentDescription)
    }

    private fun positionDigit(slotIndex: Int): String? = when (slotIndex) {
        in 1..9 -> slotIndex.toString()
        10 -> "0"
        else -> null
    }

    companion object {
        // Adaptive layout constants (S0227)
        // MIN_BUTTON_WIDTH_DP chosen so that 360 dp screen with 5 buttons keeps a single row via
        // the lookup table (maxPerRow = 4 < 5, lookup returns listOf(5)) - no regression.
        private const val MIN_BUTTON_WIDTH_DP = 58f
        // Approximate wrap_content width of the «..» button
        private const val DOT_DOT_WIDTH_DP = 44f
        // Total horizontal margin per button (2 dp left + 2 dp right)
        private const val BUTTON_MARGIN_DP = 4f
        // Font size range for button text scaling
        private const val SP_MIN = 10f
        private const val SP_MAX = 16f

        // Upper bound for button width in font interpolation and single-button capping (dp)
        private const val FONT_WIDTH_MAX_DP = 200f
        private const val MAX_BUTTON_WIDTH_DP = 200f
        private const val SINGLE_DEST_SIDE_BY_SIDE_MIN_WIDTH_DP = 500f
        private const val COMPACT_BUTTON_HEIGHT_DP = 44f
        private const val STANDARD_BUTTON_HEIGHT_DP = 48f
        private const val BUTTON_PADDING_H_DP = 8f
        private const val BUTTON_PADDING_V_DP = 4f

        // Icon of the «..» button: 44 dp footprint = 12 dp padding on each side + 20 dp icon
        private const val CUSTOM_PATH_ICON_DP = 20f

        // Splits the key hint from the destination name on a slot-numbered button
        private const val BADGE_SEPARATOR = "·"

        // Below this landscape height (a phone) Copy/Move open collapsed to their headers.
        private const val COMPACT_LANDSCAPE_MAX_HEIGHT_DP = 480

        /**
         * Maximum buttons that fit in a single row at the given available width.
         * Pure function - no side effects, covered by unit tests.
         *
         * Formula: floor((available - dotDot - dotDotMargin) / (minWidth + margin))
         */
        fun computeMaxPerRow(availableWidthDp: Float): Int {
            val usable = availableWidthDp - DOT_DOT_WIDTH_DP - BUTTON_MARGIN_DP
            if (usable <= 0f) return 0
            return (usable / (MIN_BUTTON_WIDTH_DP + BUTTON_MARGIN_DP)).toInt()
        }

        /**
         * Approximate destination button width for the densest row.
         *
         * reserveCustomPathButtonWidth is true only when all buttons share the same single row as «..».
         */
        fun computeButtonWidthDp(
            availableWidthDp: Float,
            buttonsInRow: Int,
            reserveCustomPathButtonWidth: Boolean
        ): Float {
            if (buttonsInRow <= 0) return MIN_BUTTON_WIDTH_DP

            val customPathOccupiedWidthDp = if (reserveCustomPathButtonWidth) {
                DOT_DOT_WIDTH_DP + BUTTON_MARGIN_DP
            } else {
                0f
            }
            val rowMarginsDp = BUTTON_MARGIN_DP * buttonsInRow
            return ((availableWidthDp - customPathOccupiedWidthDp - rowMarginsDp) / buttonsInRow)
                .coerceAtLeast(0f)
        }

        /**
         * Interpolate button text size from actual button width.
         * Pure function - no side effects, covered by unit tests.
         *
         * Result is clamped to [SP_MIN, SP_MAX].
         */
        fun computeFontSizeSp(buttonWidthDp: Float): Float {
            val t = ((buttonWidthDp - MIN_BUTTON_WIDTH_DP) / (FONT_WIDTH_MAX_DP - MIN_BUTTON_WIDTH_DP))
                .coerceIn(0f, 1f)
            return SP_MIN + t * (SP_MAX - SP_MIN)
        }

        /**
         * Returns a valid auto-size upper bound or null when the button should stay at [SP_MIN].
         */
        fun computeAutoSizeMaxSp(fontSizeSp: Float): Int? {
            val minSp = SP_MIN.toInt()
            val maxSp = kotlin.math.ceil(fontSizeSp.toDouble()).toInt()
                .coerceIn(minSp, SP_MAX.toInt())
            return maxSp.takeIf { it > minSp }
        }

        /**
         * Returns a fixed max width in dp when equal-weight distribution would stretch a button
         * across a wide screen; returns null when buttons should share the row with weight=1.
         */
        fun computeCappedButtonWidthDp(buttonWidthDp: Float): Float? =
            MAX_BUTTON_WIDTH_DP.takeIf { buttonWidthDp > MAX_BUTTON_WIDTH_DP }

        /** Sleeker height in landscape or compact widths so bottom panels do not crowd the media. */
        fun resolveButtonHeightDp(screenWidthDp: Float, isLandscape: Boolean): Float =
            if (screenWidthDp < SINGLE_DEST_SIDE_BY_SIDE_MIN_WIDTH_DP || isLandscape) {
                COMPACT_BUTTON_HEIGHT_DP
            } else {
                STANDARD_BUTTON_HEIGHT_DP
            }

        /**
         * Share one horizontal row between Copy and Move when both are collapsed, or when both
         * hold at most one destination on a wide screen (>= 500 dp).
         */
        fun shouldPlacePanelsSideBySide(
            copyVisible: Boolean,
            moveVisible: Boolean,
            copyCollapsed: Boolean,
            moveCollapsed: Boolean,
            destinationCount: Int,
            availableWidthDp: Float
        ): Boolean {
            if (!copyVisible || !moveVisible) return false
            val bothCollapsed = copyCollapsed && moveCollapsed
            val compactSingleDest =
                destinationCount <= 1 && availableWidthDp >= SINGLE_DEST_SIDE_BY_SIDE_MIN_WIDTH_DP
            return bothCollapsed || compactSingleDest
        }
    }
}
