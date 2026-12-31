package com.sza.fastmediasorter.ui.settings.helpers

import android.content.res.Configuration
import android.view.View
import android.widget.ScrollView
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.launcher.LauncherMeasuredGrid
import com.sza.fastmediasorter.databinding.DialogLauncherResetConfirmBinding
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.DeviceProfileType
import com.sza.fastmediasorter.domain.model.launcher.LauncherSettings
import com.sza.fastmediasorter.domain.usecase.launcher.SeedLauncherDesktopUseCase
import com.sza.fastmediasorter.ui.common.DeviceProfileUi
import com.sza.fastmediasorter.ui.common.dialog.keepActionRowWhole
import com.sza.fastmediasorter.ui.dialog.DialogKeyboardDelegate
import com.sza.fastmediasorter.ui.profile.DeviceProfilePickerDialogFragment
import com.sza.fastmediasorter.ui.settings.LauncherResetDraft
import com.sza.fastmediasorter.ui.settings.LauncherSettingsViewModel
import com.sza.fastmediasorter.util.showBoundTo
import com.sza.fastmediasorter.utils.tvOverscanInsets
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Resolved viewport grid and taskbar metadata shared by reset and desktop rebuild previews. */
internal data class LauncherPreviewGeometry(
    val grid: LauncherMeasuredGrid,
    val taskbarRows: Int,
    val taskbarPlacement: String,
)

/**
 * Computes the Screen-0 preview grid using the same window insets, grid side padding, taskbar rows,
 * taskbar edge, and page-indicator reservation as LauncherDesktopGeometryManager.
 */
internal fun resolveLauncherPreviewGeometry(
    fragment: Fragment,
    launcher: LauncherSettings,
    densityFactor: Float,
): LauncherPreviewGeometry {
    val resources = fragment.resources
    val density = resources.displayMetrics.density.takeIf { it > 0f } ?: 1f
    val config = resources.configuration
    val decorView = fragment.activity?.window?.decorView
    val rootInsets = decorView?.let { ViewCompat.getRootWindowInsets(it) }

    val windowWidthDp: Float
    val windowHeightDp: Float
    val horizontalInsetsDp: Float
    val topChromeDp: Float
    val bottomInsetDp: Float
    val measuredDecor = decorView?.takeIf { it.width > 0 && it.height > 0 }
    if (measuredDecor != null && rootInsets != null) {
        windowWidthDp = measuredDecor.width / density
        windowHeightDp = measuredDecor.height / density
        val navBars = rootInsets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.navigationBars())
        val statusBars = rootInsets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.statusBars())
        val cutout = rootInsets.getInsets(WindowInsetsCompat.Type.displayCutout())
        val leftInsetPx = maxOf(navBars.left, statusBars.left, cutout.left)
        val rightInsetPx = maxOf(navBars.right, statusBars.right, cutout.right)
        horizontalInsetsDp = (leftInsetPx + rightInsetPx) / density
        topChromeDp = if (launcher.replaceSystemStatusArea) {
            maxOf(LauncherMeasuredGrid.DEFAULT_STATUS_BAR_HEIGHT_DP, cutout.top / density)
        } else {
            maxOf(statusBars.top / density, cutout.top / density)
        }
        bottomInsetDp = maxOf(navBars.bottom, cutout.bottom) / density
    } else {
        windowWidthDp = config.screenWidthDp.toFloat()
        windowHeightDp = config.screenHeightDp.toFloat()
        horizontalInsetsDp = 0f
        topChromeDp = if (launcher.replaceSystemStatusArea) {
            LauncherMeasuredGrid.DEFAULT_STATUS_BAR_HEIGHT_DP
        } else {
            0f
        }
        bottomInsetDp = 0f
    }

    // The launcher pads its own root by the TV overscan, so its grid loses that band besides the system bars.
    val overscan = fragment.requireContext().tvOverscanInsets()
    val isLandscape = config.orientation == Configuration.ORIENTATION_LANDSCAPE
    val placement = if (isLandscape) launcher.taskbarPlacementLandscape else launcher.taskbarPlacement
    val taskbarRows = launcher.taskbarRows.coerceIn(
        AppSettings.MIN_LAUNCHER_TASKBAR_ROWS,
        AppSettings.MAX_LAUNCHER_TASKBAR_ROWS,
    )
    val isVertical = placement == AppSettings.LAUNCHER_TASKBAR_PLACEMENT_LEFT ||
        placement == AppSettings.LAUNCHER_TASKBAR_PLACEMENT_RIGHT
    val isTop = placement == AppSettings.LAUNCHER_TASKBAR_PLACEMENT_TOP
    val gridSidePaddingDp = resources.getDimension(R.dimen.launcher_grid_side_padding) / density
    val grid = LauncherMeasuredGrid.estimateForViewport(
        LauncherMeasuredGrid.ViewportSpec(
            windowWidthDp = windowWidthDp,
            windowHeightDp = windowHeightDp,
            densityFactor = densityFactor,
            configScreenWidthDp = config.screenWidthDp.toFloat(),
            horizontalInsetsDp = horizontalInsetsDp + (overscan.left + overscan.right) / density,
            topChromeDp = topChromeDp + overscan.top / density,
            bottomInsetDp = bottomInsetDp + overscan.bottom / density,
            gridSidePaddingDp = gridSidePaddingDp,
            taskbarRows = taskbarRows,
            isTaskbarVertical = isVertical,
            isTaskbarTop = isTop,
            strongFocusFrame = launcher.strongFocusFrame,
        ),
    )
    return LauncherPreviewGeometry(
        grid = grid,
        taskbarRows = taskbarRows,
        taskbarPlacement = placement,
    )
}

/**
 * Shows [hintView] whenever [previewContainer] is visible and [scrollView] can scroll further down.
 * Returns a cleanup callback that removes attached listeners when the dialog closes.
 */
internal fun bindPreviewScrollHint(
    scrollView: ScrollView,
    previewContainer: View,
    hintView: View,
): () -> Unit {
    val update = {
        hintView.isVisible = previewContainer.isVisible && scrollView.canScrollVertically(1)
    }
    val layoutListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> update() }
    val childView = scrollView.getChildAt(0)
    scrollView.setOnScrollChangeListener { _, _, _, _, _ -> update() }
    scrollView.addOnLayoutChangeListener(layoutListener)
    childView?.addOnLayoutChangeListener(layoutListener)
    hintView.setOnClickListener {
        val scrollTarget = scrollView.getChildAt(0)?.bottom ?: 0
        scrollView.smoothScrollTo(0, scrollTarget)
    }
    scrollView.post { update() }
    return {
        scrollView.setOnScrollChangeListener(null as View.OnScrollChangeListener?)
        scrollView.removeOnLayoutChangeListener(layoutListener)
        childView?.removeOnLayoutChangeListener(layoutListener)
        hintView.setOnClickListener(null)
    }
}

/**
 * Manages the launcher reset confirmation dialog: shows and edits the target device type,
 * flags weak automatic guesses, preselects density per type, warns when changing type affects
 * other settings, and renders a live Screen-0 preview.
 */
class LauncherResetDialogManager(
    private val fragment: Fragment,
    private val launcherViewModel: LauncherSettingsViewModel,
) {

    private var openJob: Job? = null
    private var previewJob: Job? = null
    private var profileUpdateJob: Job? = null

    private var initialProfileType: DeviceProfileType = DeviceProfileType.PERSONAL_SMARTPHONE
    private var selectedProfileType: DeviceProfileType = DeviceProfileType.PERSONAL_SMARTPHONE
    private var selectedDensity: Float = AppSettings.DEFAULT_LAUNCHER_DENSITY_FACTOR
    private var showGuessedTag: Boolean = false
    private var cachedInputs: SeedLauncherDesktopUseCase.StarterSeedInputs? = null

    private var activeBinding: DialogLauncherResetConfirmBinding? = null
    private var activeDialog: AlertDialog? = null
    private var cleanupScrollHint: (() -> Unit)? = null

    /** Registers the fragment result listener for the shared device-type picker. */
    fun registerPickerListener() {
        fragment.childFragmentManager.setFragmentResultListener(
            REQUEST_KEY_RESET_PROFILE,
            fragment.viewLifecycleOwner,
        ) { _, bundle ->
            val name = bundle.getString(DeviceProfilePickerDialogFragment.RESULT_PROFILE)
                ?: return@setFragmentResultListener
            val picked = runCatching { DeviceProfileType.valueOf(name) }.getOrNull()
                ?: return@setFragmentResultListener
            onProfilePicked(picked)
        }
    }

    /** Loads the current profile, preset density, and opens the reset confirmation dialog. */
    fun show() {
        openJob?.cancel()
        openJob = fragment.viewLifecycleOwner.lifecycleScope.launch {
            val currentProfile = launcherViewModel.currentProfile()
            initialProfileType = currentProfile.type
            selectedProfileType = currentProfile.type
            showGuessedTag = currentProfile.isWeakAutomaticGuess
            selectedDensity = launcherViewModel.presetDensityFactor(selectedProfileType)

            showConfirmation()
            loadPreview()
        }
    }

    /** Raises the confirmation again, with its choices, after a recreation closed it unanswered. */
    fun restorePending() {
        val draft = launcherViewModel.pendingReset
        if (draft == null || activeDialog != null) return
        initialProfileType = draft.initialType
        selectedProfileType = draft.selectedType
        selectedDensity = draft.densityFactor
        showGuessedTag = draft.isTypeGuessed
        showConfirmation()
        openJob?.cancel()
        openJob = fragment.viewLifecycleOwner.lifecycleScope.launch { loadPreview() }
    }

    private fun showConfirmation() {
        val content = DialogLauncherResetConfirmBinding.inflate(fragment.layoutInflater)
        bindResetViews(content)

        val dialog = MaterialAlertDialogBuilder(
            fragment.requireContext(),
            R.style.ThemeOverlay_FastMediaSorter_MaterialAlertDialog_Destructive,
        )
            .setTitle(R.string.launcher_settings_reset_title)
            .setView(content.root)
            .setPositiveButton(R.string.reset) { _, _ ->
                launcherViewModel.resetToDefaults(selectedDensity, selectedProfileType)
            }
            .setNegativeButton(R.string.cancel, null)
            .create()
        val host = fragment.requireActivity()
        dialog.setOnDismissListener {
            // A rotation dismisses the window too; only an answer forgets the confirmation.
            if (!host.isChangingConfigurations) launcherViewModel.pendingReset = null
            clearActiveDialogRefs()
        }
        activeBinding = content
        activeDialog = dialog
        cleanupScrollHint = bindPreviewScrollHint(
            scrollView = content.scrollResetContent,
            previewContainer = content.containerResetPreview,
            hintView = content.textResetScrollHint,
        )
        dialog.showBoundTo(fragment)
        // At a large font the two actions stack, and without this the second one is cut by the window edge.
        dialog.keepActionRowWhole()
        DialogKeyboardDelegate.applyTo(dialog, onConfirm = { dialog.dismiss() })
        saveDraft()
    }

    private suspend fun loadPreview() {
        cachedInputs = launcherViewModel.capturePreviewInputs()
        refreshPreview()
    }

    private fun saveDraft() {
        launcherViewModel.pendingReset = LauncherResetDraft(
            initialType = initialProfileType,
            selectedType = selectedProfileType,
            densityFactor = selectedDensity,
            isTypeGuessed = showGuessedTag,
        )
    }

    /** Cancels in-flight preview work and clears view references on view destruction. */
    fun release() {
        openJob?.cancel()
        previewJob?.cancel()
        profileUpdateJob?.cancel()
        openJob = null
        previewJob = null
        profileUpdateJob = null
        activeDialog?.takeIf { it.isShowing }?.dismiss()
        clearActiveDialogRefs()
    }

    private fun bindResetViews(content: DialogLauncherResetConfirmBinding) {
        content.rowResetDensity.setEntries(
            listOf(
                fragment.getText(R.string.launcher_settings_density_sparse),
                fragment.getText(R.string.launcher_settings_density_default),
                fragment.getText(R.string.launcher_settings_density_dense),
                fragment.getText(R.string.launcher_settings_density_densest),
            ),
        )
        content.rowResetDensity.setSelection(densityIndexOf(selectedDensity))
        content.rowResetDensity.setOnItemSelectedListener { index ->
            val safeIndex = densityIndexOrDefault(index)
            selectedDensity = AppSettings.LAUNCHER_DENSITY_OPTIONS[safeIndex]
            saveDraft()
            refreshPreview()
        }
        content.btnResetChangeDeviceType.setOnClickListener {
            DeviceProfilePickerDialogFragment.newInstance(
                current = selectedProfileType,
                recommended = null,
                warnOnApply = false,
                requestKey = REQUEST_KEY_RESET_PROFILE,
            ).show(fragment.childFragmentManager, DeviceProfilePickerDialogFragment.TAG)
        }
        renderDeviceTypeRow(content)
    }

    private fun onProfilePicked(picked: DeviceProfileType) {
        selectedProfileType = picked
        showGuessedTag = false
        val content = activeBinding ?: return
        renderDeviceTypeRow(content)
        profileUpdateJob?.cancel()
        profileUpdateJob = fragment.viewLifecycleOwner.lifecycleScope.launch {
            selectedDensity = launcherViewModel.presetDensityFactor(picked)
            content.rowResetDensity.setSelection(densityIndexOf(selectedDensity))
            saveDraft()
            refreshPreview()
        }
    }

    private fun renderDeviceTypeRow(content: DialogLauncherResetConfirmBinding) {
        val baseTitle = fragment.getString(DeviceProfileUi.titleRes(selectedProfileType))
        val displayedType = if (showGuessedTag) {
            fragment.getString(R.string.launcher_reset_device_type_guessed, baseTitle)
        } else {
            baseTitle
        }
        content.textResetDeviceType.text =
            fragment.getString(R.string.launcher_reset_device_type_label, displayedType)
        content.textResetProfileChangeNote.isVisible = selectedProfileType != initialProfileType
    }

    private fun refreshPreview() {
        if (activeBinding == null) return
        previewJob?.cancel()
        previewJob = fragment.viewLifecycleOwner.lifecycleScope.launch {
            val freshLauncher = launcherViewModel.freshInstallLauncherSettings(selectedProfileType)
            val geometry = resolveLauncherPreviewGeometry(
                fragment = fragment,
                launcher = freshLauncher,
                densityFactor = selectedDensity,
            )
            val preview = launcherViewModel.buildStarterPreview(
                profile = selectedProfileType,
                grid = geometry.grid,
                inputs = cachedInputs,
                taskbarRows = geometry.taskbarRows,
                taskbarPlacement = geometry.taskbarPlacement,
            )
            val currentBinding = activeBinding ?: return@launch
            if (preview != null && preview.tiles.isNotEmpty()) {
                currentBinding.containerResetPreview.isVisible = true
                currentBinding.viewLauncherStarterPreview.setPreview(preview) {
                    activeBinding?.containerResetPreview?.isVisible = false
                    activeBinding?.textResetScrollHint?.isVisible = false
                }
            } else {
                currentBinding.containerResetPreview.isVisible = false
                currentBinding.textResetScrollHint.isVisible = false
                currentBinding.viewLauncherStarterPreview.setPreview(null)
            }
            currentBinding.scrollResetContent.post {
                val binding = activeBinding ?: return@post
                binding.textResetScrollHint.isVisible =
                    binding.containerResetPreview.isVisible && binding.scrollResetContent.canScrollVertically(1)
            }
        }
    }

    private fun clearActiveDialogRefs() {
        cleanupScrollHint?.invoke()
        cleanupScrollHint = null
        previewJob?.cancel()
        previewJob = null
        activeBinding = null
        activeDialog = null
    }

    private fun densityIndexOf(factor: Float): Int =
        densityIndexOrDefault(AppSettings.LAUNCHER_DENSITY_OPTIONS.indexOf(factor))

    private fun densityIndexOrDefault(index: Int): Int =
        if (index in AppSettings.LAUNCHER_DENSITY_OPTIONS.indices) index else DEFAULT_DENSITY_INDEX

    private companion object {
        const val REQUEST_KEY_RESET_PROFILE = "launcher_reset_device_profile_picker"
        val DEFAULT_DENSITY_INDEX =
            AppSettings.LAUNCHER_DENSITY_OPTIONS
                .indexOfFirst {
                    kotlin.math.abs(it - AppSettings.DEFAULT_LAUNCHER_DENSITY_FACTOR) < OPTION_MATCH_EPSILON
                }
                .coerceAtLeast(0)
        const val OPTION_MATCH_EPSILON = 0.01f
    }
}
