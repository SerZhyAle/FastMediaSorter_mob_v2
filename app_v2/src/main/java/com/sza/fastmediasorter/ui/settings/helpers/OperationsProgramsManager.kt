package com.sza.fastmediasorter.ui.settings.helpers

import androidx.core.view.isVisible
import androidx.lifecycle.findViewTreeLifecycleOwner
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.FragmentSettingsDestinationsBinding
import com.sza.fastmediasorter.domain.filler.FillerPendingCleanup
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.ui.settings.SettingsViewModel
import com.sza.fastmediasorter.ui.tourist.customization.TouristTileCustomizationActivity
import com.sza.fastmediasorter.utils.collectOnLifecycle
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import timber.log.Timber

/**
 * S2516: owns the sub-program switches on the Operations tab - the calculator, the network monitor,
 * system information, the embedded game, both screen lights and the mirror.
 *
 * They moved out of `OperationsSettingsFragment` because adding the water flashlight's row took that
 * class past detekt's `LargeClass` ceiling. The group is the natural seam rather than an arbitrary
 * slice: every row here answers one question - is this sub-program offered to the user - and each is
 * one boolean on [AppSettings] with no other effect, which is why [render] can treat all seven the
 * same way.
 *
 * The network monitor is the one row that can be absent from a build, so its availability arrives as a
 * constructor value the way [OperationsCaptureManager] takes the screen-recording one, rather than by
 * this manager reaching for the contract itself.
 *
 * S2776 added the eighth row, the flashlight shade shortcut, and it is the one exception to the
 * paragraph above: it is still one boolean, but switching it ON needs the notification permission
 * first. That request and the device's flash-unit answer come from a collaborator built here from the
 * binding, deliberately not passed in - the host is exactly at detekt's `LargeClass` ceiling and one
 * more constructor argument on it is one too many.
 *
 * S4542 added Filler, one more plain one-boolean row. Its subtitle is the one dynamic part of the group:
 * while the journal still lists files of an interrupted run, the caption says why a switched-off program
 * stays in the list.
 */
class OperationsProgramsManager(
    private val binding: FragmentSettingsDestinationsBinding,
    private val viewModel: SettingsViewModel,
    private val networkMonitorAvailableInBuild: Boolean,
    private val isUpdatingFromSettings: () -> Boolean,
) {

    // Built here from the binding this manager already holds, so the flashlight row costs the host
    // class not one statement - it sits exactly at detekt's LargeClass ceiling (S2776).
    private val flashlightShortcut =
        OperationsFlashlightShortcutPermissionManager(
            binding.root.context,
            binding.root.findViewTreeLifecycleOwner(),
        ) { viewModel }

    // S4542: read through an entry point because SettingsViewModel sits at detekt's LongParameterList
    // ceiling, and the caption is the only consumer of the journal's leftover state on this screen.
    private val fillerPendingCleanup: FillerPendingCleanup by lazy {
        EntryPointAccessors.fromApplication(
            binding.root.context.applicationContext,
            FillerPendingCleanupEntryPoint::class.java,
        ).fillerPendingCleanup()
    }

    fun setup() {
        binding.rowEnableCalculator.setOnCheckedChangeListener { isChecked ->
            if (isUpdatingFromSettings()) return@setOnCheckedChangeListener
            viewModel.updateSettings { it.withPrograms { copy(enableCalculator = isChecked) } }
        }
        binding.rowEnableStopwatch.setOnCheckedChangeListener { isChecked ->
            if (isUpdatingFromSettings()) return@setOnCheckedChangeListener
            viewModel.updateSettings { it.withPrograms { copy(enableStopwatch = isChecked) } }
        }
        binding.rowEnableNetworkMonitor.setOnCheckedChangeListener { isChecked ->
            if (isUpdatingFromSettings()) return@setOnCheckedChangeListener
            viewModel.updateSettings { it.withPrograms { copy(enableNetworkMonitor = isChecked) } }
        }
        binding.rowEnableSystemInfo.setOnCheckedChangeListener { isChecked ->
            if (isUpdatingFromSettings()) return@setOnCheckedChangeListener
            viewModel.updateSettings { it.withPrograms { copy(enableSystemInfo = isChecked) } }
        }
        binding.rowEnableTourist.setOnCheckedChangeListener { isChecked ->
            if (isUpdatingFromSettings()) return@setOnCheckedChangeListener
            viewModel.updateSettings { it.withPrograms { copy(enableTourist = isChecked) } }
        }
        binding.rowCustomizeTouristTiles.setOnRowClickListener {
            val context = binding.root.context
            context.startActivity(TouristTileCustomizationActivity.createIntent(context))
        }
        binding.rowEnableNotes.setOnCheckedChangeListener { isChecked ->
            if (isUpdatingFromSettings()) return@setOnCheckedChangeListener
            viewModel.updateSettings { it.withPrograms { copy(enableNotes = isChecked) } }
        }
        binding.rowEnableFeedback.setOnCheckedChangeListener { isChecked ->
            if (isUpdatingFromSettings()) return@setOnCheckedChangeListener
            viewModel.updateSettings { it.withPrograms { copy(enableFeedback = isChecked) } }
        }
        binding.rowEmbeddedGame.setOnCheckedChangeListener { isChecked ->
            if (isUpdatingFromSettings()) return@setOnCheckedChangeListener
            viewModel.updateEmbeddedGameEnabled(isChecked)
        }
        setupUtilityPrograms()
    }

    private fun setupUtilityPrograms() {
        binding.rowFrontFlashlight.setOnCheckedChangeListener { isChecked ->
            if (isUpdatingFromSettings()) return@setOnCheckedChangeListener
            Timber.d("front flashlight toggle -> $isChecked")
            viewModel.updateSettings { it.withPrograms { copy(frontFlashlightEnabled = isChecked) } }
        }
        binding.rowWaterFlashlight.setOnCheckedChangeListener { isChecked ->
            if (isUpdatingFromSettings()) return@setOnCheckedChangeListener
            Timber.d("water flashlight toggle -> $isChecked")
            viewModel.updateSettings { it.withPrograms { copy(waterFlashlightEnabled = isChecked) } }
        }
        binding.rowEnableSos.setOnCheckedChangeListener { isChecked ->
            if (isUpdatingFromSettings()) return@setOnCheckedChangeListener
            Timber.d("sos program toggle -> $isChecked")
            viewModel.updateSettings { it.withPrograms { copy(enableSos = isChecked) } }
        }
        binding.rowFlashlightShortcut.setOnCheckedChangeListener { isChecked ->
            if (isUpdatingFromSettings()) return@setOnCheckedChangeListener
            if (isChecked && !flashlightShortcut.ensureGranted()) {
                // The request is now on screen; the row stays off until its grant callback writes the
                // setting, so a denial leaves the switch honest instead of on and producing nothing.
                binding.rowFlashlightShortcut.setCheckedSilently(false)
                return@setOnCheckedChangeListener
            }
            viewModel.updateSettings {
                it.withPrograms { copy(flashlightShortcutNotificationEnabled = isChecked) }
            }
        }
        binding.rowMirror.setOnCheckedChangeListener { isChecked ->
            if (isUpdatingFromSettings()) return@setOnCheckedChangeListener
            Timber.d("mirror toggle -> $isChecked")
            viewModel.updateSettings { it.withPrograms { copy(mirrorEnabled = isChecked) } }
        }
        binding.rowEnableFiller.setOnCheckedChangeListener { isChecked ->
            if (isUpdatingFromSettings()) return@setOnCheckedChangeListener
            viewModel.updateSettings { it.withPrograms { copy(enableFiller = isChecked) } }
        }
        binding.root.findViewTreeLifecycleOwner()?.collectOnLifecycle(fillerPendingCleanup.hasPending) { pending ->
            val caption = if (pending) {
                R.string.filler_settings_toggle_subtitle_pending
            } else {
                R.string.filler_settings_toggle_subtitle
            }
            binding.rowEnableFiller.setSubtitle(caption)
        }
    }

    fun render(settings: AppSettings) {
        if (binding.rowEnableCalculator.isChecked != settings.enableCalculator) {
            binding.rowEnableCalculator.setCheckedSilently(settings.enableCalculator)
        }
        // No visibility line: S1411 §6.5 makes the stopwatch universal across flavors, so unlike the
        // Monitor below the row is never absent from a build.
        if (binding.rowEnableStopwatch.isChecked != settings.enableStopwatch) {
            binding.rowEnableStopwatch.setCheckedSilently(settings.enableStopwatch)
        }
        binding.rowOpenStopwatchSettings.isEnabled = settings.enableStopwatch
        binding.rowEnableNetworkMonitor.isVisible = networkMonitorAvailableInBuild
        if (binding.rowEnableNetworkMonitor.isChecked != settings.enableNetworkMonitor) {
            binding.rowEnableNetworkMonitor.setCheckedSilently(settings.enableNetworkMonitor)
        }
        // No visibility line, unlike the Monitor above: system information is compiled into every
        // flavor, so the row is never absent from a build.
        if (binding.rowEnableSystemInfo.isChecked != settings.enableSystemInfo) {
            binding.rowEnableSystemInfo.setCheckedSilently(settings.enableSystemInfo)
        }
        if (binding.rowEnableTourist.isChecked != settings.enableTourist) {
            binding.rowEnableTourist.setCheckedSilently(settings.enableTourist)
        }
        binding.rowCustomizeTouristTiles.isEnabled = settings.enableTourist
        if (binding.rowEnableNotes.isChecked != settings.enableNotes) {
            binding.rowEnableNotes.setCheckedSilently(settings.enableNotes)
        }
        if (binding.rowEnableFeedback.isChecked != settings.enableFeedback) {
            binding.rowEnableFeedback.setCheckedSilently(settings.enableFeedback)
        }
        if (binding.rowEmbeddedGame.isChecked != settings.embeddedGameEnabled) {
            binding.rowEmbeddedGame.setCheckedSilently(settings.embeddedGameEnabled)
        }
        if (binding.rowFrontFlashlight.isChecked != settings.frontFlashlightEnabled) {
            binding.rowFrontFlashlight.setCheckedSilently(settings.frontFlashlightEnabled)
        }
        if (binding.rowWaterFlashlight.isChecked != settings.waterFlashlightEnabled) {
            binding.rowWaterFlashlight.setCheckedSilently(settings.waterFlashlightEnabled)
        }
        // No visibility line, unlike the shade shortcut below: the siren and the lit screen work on a
        // phone with no flash unit, so the program is never absent from a device (S3216).
        if (binding.rowEnableSos.isChecked != settings.enableSos) {
            binding.rowEnableSos.setCheckedSilently(settings.enableSos)
        }
        // S2776: hidden where the device has no flash unit, so the row never offers what the hardware
        // cannot do - the same reason the Monitor row above checks its build.
        binding.rowFlashlightShortcut.isVisible = flashlightShortcut.isFlashUnitAvailable
        if (binding.rowFlashlightShortcut.isChecked != settings.flashlightShortcutNotificationEnabled) {
            binding.rowFlashlightShortcut.setCheckedSilently(settings.flashlightShortcutNotificationEnabled)
        }
        if (binding.rowMirror.isChecked != settings.mirrorEnabled) {
            binding.rowMirror.setCheckedSilently(settings.mirrorEnabled)
        }
        // No visibility line: Filler is compiled into every flavor (S4542).
        if (binding.rowEnableFiller.isChecked != settings.enableFiller) {
            binding.rowEnableFiller.setCheckedSilently(settings.enableFiller)
        }
    }

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface FillerPendingCleanupEntryPoint {
        fun fillerPendingCleanup(): FillerPendingCleanup
    }
}
