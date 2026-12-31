package com.sza.fastmediasorter.ui.settings.helpers

import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.launcher.LauncherPrimaryWindowManager
import com.sza.fastmediasorter.core.launcher.LauncherRoleManager
import com.sza.fastmediasorter.data.model.DeviceProfileType
import com.sza.fastmediasorter.databinding.FragmentSettingsGeneralBinding
import com.sza.fastmediasorter.domain.launcher.LauncherModeContract
import com.sza.fastmediasorter.domain.launcher.LauncherPrimaryWindow
import com.sza.fastmediasorter.ui.common.DeviceProfileUi
import com.sza.fastmediasorter.ui.profile.DeviceProfilePickerDialogFragment
import com.sza.fastmediasorter.ui.settings.LauncherSettingsViewModel
import com.sza.fastmediasorter.ui.settings.SettingsProfileViewModel
import com.sza.fastmediasorter.util.showBoundTo
import com.sza.fastmediasorter.utils.collectOnLifecycle
import kotlinx.coroutines.launch

/**
 * S0327: owns the "Device Profile" row in Settings -> General.
 *
 * Keeps the row text in sync with the current device profile and opens the shared device-profile
 * picker on click. The picker surfaces the overwrite warning (warnOnApply = true); on confirm the
 * chosen profile is applied through [SettingsProfileViewModel], and when the launcher desktop is
 * active or seeded, [LauncherDesktopRebuildDialogManager] offers to rebuild it for the new type.
 */
class GeneralSettingsProfileHelper(
    private val binding: FragmentSettingsGeneralBinding,
    private val viewModel: SettingsProfileViewModel,
    private val launcherViewModel: LauncherSettingsViewModel,
    private val launcherModeContract: LauncherModeContract,
    private val launcherPrimaryWindowManager: LauncherPrimaryWindowManager,
    private val launcherRoleManager: LauncherRoleManager,
    private val fragment: Fragment,
) {

    private val rebuildDialogManager = LauncherDesktopRebuildDialogManager(fragment, launcherViewModel)

    fun setup() {
        fragment.childFragmentManager.setFragmentResultListener(
            DeviceProfilePickerDialogFragment.RESULT_KEY,
            fragment.viewLifecycleOwner,
        ) { _, bundle ->
            val name = bundle.getString(DeviceProfilePickerDialogFragment.RESULT_PROFILE)
                ?: return@setFragmentResultListener
            runCatching { DeviceProfileType.valueOf(name) }.getOrNull()
                ?.let { type ->
                    val previousType = viewModel.currentProfile.value?.type
                    fragment.viewLifecycleOwner.lifecycleScope.launch {
                        if (!viewModel.shouldConfirmAllFilesProvision(type)) {
                            applyAndOfferRebuild(type, previousType, ensureAllFilesResource = false)
                            return@launch
                        }

                        MaterialAlertDialogBuilder(fragment.requireContext())
                            .setTitle(R.string.settings_all_files_profile_confirm_title)
                            .setMessage(R.string.settings_all_files_profile_confirm_message)
                            .setPositiveButton(R.string.yes) { _, _ ->
                                fragment.viewLifecycleOwner.lifecycleScope.launch {
                                    applyAndOfferRebuild(type, previousType, ensureAllFilesResource = true)
                                }
                            }
                            .setNegativeButton(R.string.no, null)
                            .showBoundTo(fragment)
                    }
                }
        }

        binding.rowDeviceProfile.setOnRowClickListener {
            val current = viewModel.currentProfile.value?.type ?: DeviceProfileType.PERSONAL_SMARTPHONE
            DeviceProfilePickerDialogFragment.newInstance(
                current = current,
                recommended = null,
                warnOnApply = true,
            ).show(fragment.childFragmentManager, DeviceProfilePickerDialogFragment.TAG)
        }

        fragment.viewLifecycleOwner.collectOnLifecycle(viewModel.currentProfile) { currentProfile ->
            currentProfile?.let { profile ->
                binding.rowDeviceProfile.setValue(fragment.getString(DeviceProfileUi.titleRes(profile.type)))
            }
        }

        fragment.viewLifecycleOwner.collectOnLifecycle(launcherViewModel.resetResult) { succeeded ->
            if (succeeded) {
                launcherRoleManager.applyPlaceShareState(false)
            }
            Toast.makeText(
                fragment.requireContext(),
                if (succeeded) {
                    R.string.launcher_rebuild_desktop_success
                } else {
                    R.string.launcher_settings_reset_failed
                },
                Toast.LENGTH_LONG,
            ).show()
        }

        // A rotation recreated the screen under an unanswered offer.
        launcherViewModel.pendingRebuildType?.let(rebuildDialogManager::show)
    }

    /** Releases pending rebuild-preview work when the General settings view is destroyed. */
    fun release() {
        rebuildDialogManager.release()
    }

    private suspend fun applyAndOfferRebuild(
        type: DeviceProfileType,
        previousType: DeviceProfileType?,
        ensureAllFilesResource: Boolean,
    ) {
        viewModel.saveProfileAndApply(type, ensureAllFilesResource = ensureAllFilesResource)
        val shouldOfferRebuild = previousType != null &&
            type != previousType &&
            launcherModeContract.isAvailableInBuild &&
            (
                launcherPrimaryWindowManager.getCurrentChoice() != LauncherPrimaryWindow.RESOURCE_MANAGER ||
                    launcherViewModel.hasSeededDesktop()
                )
        if (shouldOfferRebuild) {
            rebuildDialogManager.show(type)
        }
    }
}
