package com.sza.fastmediasorter.ui.settings.helpers

import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.launcher.LauncherMeasuredGrid
import com.sza.fastmediasorter.databinding.DialogLauncherResetConfirmBinding
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.domain.model.DeviceProfileType
import com.sza.fastmediasorter.domain.usecase.launcher.SeedLauncherDesktopUseCase
import com.sza.fastmediasorter.ui.common.DeviceProfileUi
import com.sza.fastmediasorter.ui.dialog.DialogKeyboardDelegate
import com.sza.fastmediasorter.ui.profile.DeviceProfilePickerDialogFragment
import com.sza.fastmediasorter.ui.settings.LauncherSettingsViewModel
import com.sza.fastmediasorter.util.showBoundTo
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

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
            dialog.setOnDismissListener { clearActiveDialogRefs() }
            activeBinding = content
            activeDialog = dialog
            dialog.showBoundTo(fragment)
            DialogKeyboardDelegate.applyTo(dialog, onConfirm = { dialog.dismiss() })

            cachedInputs = launcherViewModel.capturePreviewInputs()
            refreshPreview()
        }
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
        val content = activeBinding ?: return
        previewJob?.cancel()
        previewJob = fragment.viewLifecycleOwner.lifecycleScope.launch {
            val config = fragment.resources.configuration
            val grid = LauncherMeasuredGrid.estimateForScreen(
                screenWidthDp = config.screenWidthDp,
                screenHeightDp = config.screenHeightDp,
                densityFactor = selectedDensity,
            )
            val preview = launcherViewModel.buildStarterPreview(
                profile = selectedProfileType,
                grid = grid,
                inputs = cachedInputs,
            )
            val currentBinding = activeBinding ?: return@launch
            if (preview != null && preview.tiles.isNotEmpty()) {
                currentBinding.containerResetPreview.isVisible = true
                currentBinding.viewLauncherStarterPreview.setPreview(preview) {
                    activeBinding?.containerResetPreview?.isVisible = false
                }
            } else {
                currentBinding.containerResetPreview.isVisible = false
                currentBinding.viewLauncherStarterPreview.setPreview(null)
            }
        }
    }

    private fun clearActiveDialogRefs() {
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
