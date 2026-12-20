package com.sza.fastmediasorter.ui.settings.helpers

import android.content.Intent
import android.graphics.Rect
import androidx.activity.result.ActivityResultLauncher
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.launcher.LauncherPrimaryWindowManager
import com.sza.fastmediasorter.core.launcher.LauncherRoleManager
import com.sza.fastmediasorter.core.util.XrDeviceProbe
import com.sza.fastmediasorter.databinding.FragmentSettingsGeneralBinding
import com.sza.fastmediasorter.domain.launcher.LauncherModeContract
import com.sza.fastmediasorter.domain.launcher.LauncherPrimaryWindow
import com.sza.fastmediasorter.ui.settings.LauncherSettingsDialogFragment
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * S1088: owns the System-launcher entry in General -> Interface.
 * S3024: Consolidated primary window choice (Home screen, Desktop in-app, Main screen)
 * backed by [LauncherPrimaryWindowManager] plus the button that opens [LauncherSettingsDialogFragment]
 * for the launcher's own settings. Hidden when the build has no launcher surface
 * ([LauncherModeContract.isAvailableInBuild]).
 *
 * S1107: this General screen also issues the HOME-role request left pending by onboarding (the finishing
 * Welcome frame cannot present it). The request is deferred past the first-run recreation storm so it
 * fires from a surviving instance - see [handleLauncherRoleDeepLink].
 */
class GeneralSettingsLauncherHelper(
    private val binding: FragmentSettingsGeneralBinding,
    private val fragment: Fragment,
    private val launcherModeContract: LauncherModeContract,
    private val launcherRoleManager: LauncherRoleManager,
    private val launcherPrimaryWindowManager: LauncherPrimaryWindowManager,
    private val launcherRoleLauncher: ActivityResultLauncher<Intent>,
    private val scopeProvider: () -> CoroutineScope = { fragment.viewLifecycleOwner.lifecycleScope },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {

    private val coroutineScope: CoroutineScope
        get() = scopeProvider()

    // Guards against scheduling the deferred role request more than once per Activity instance
    // (onResume can fire repeatedly). Reset naturally: each recreated instance gets a fresh helper.
    private var roleRequestScheduled = false

    // Visible order of the row; HOME_SCREEN is absent where the role cannot be offered (Googlebook).
    private var choices: List<LauncherPrimaryWindow> = LauncherPrimaryWindow.choicesFor(homeRoleOfferable = true)

    // S5319: set once the user picks Desktop or Resource list in this visit; a choice read back on resume
    // was made earlier, so repeating "applies at the next start" for it would be noise.
    private var nextStartNoteVisible = false

    fun setup() {
        if (!launcherModeContract.isAvailableInBuild) {
            binding.rowLauncherPrimaryWindow.isVisible = false
            binding.rowLauncherSettings.isVisible = false
            binding.textLauncherPrimaryHint.isVisible = false
            return
        }
        val showSystemLauncher = !XrDeviceProbe.isXrDevice(fragment.requireContext())
        binding.rowLauncherPrimaryWindow.isVisible = showSystemLauncher
        binding.rowLauncherSettings.isVisible = showSystemLauncher
        if (!showSystemLauncher) {
            binding.textLauncherPrimaryHint.isVisible = false
            return
        }

        choices = launcherPrimaryWindowManager.availableChoices()
        val labels = fragment.resources.getStringArray(R.array.launcher_primary_window_options)
        binding.rowLauncherPrimaryWindow.setEntries(choices.map { labels[it.ordinal] })
        binding.rowLauncherPrimaryWindow.setOnItemSelectedListener { position ->
            val choice = choices.getOrNull(position) ?: return@setOnItemSelectedListener
            val host = fragment.activity ?: return@setOnItemSelectedListener
            coroutineScope.launch {
                withContext(ioDispatcher) {
                    launcherPrimaryWindowManager.applyChoice(choice)
                }
                if (choice == LauncherPrimaryWindow.HOME_SCREEN) {
                    val roleIntent = withContext(ioDispatcher) {
                        // applyChoice left the onboarding request pending with zero attempts, and this row issues
                        // the request itself. Without the recorded attempt the flag outlives a role later handed
                        // back to another launcher, and the next visit to Settings asks for the role again.
                        launcherRoleManager.recordRoleRequestAttempt()
                        launcherRoleManager.enableModeForRequest()
                    }
                    if (roleIntent != null) {
                        launcherRoleLauncher.launch(roleIntent)
                    } else {
                        launcherRoleManager.openHomeChooser(host)
                    }
                }
                nextStartNoteVisible = choice != LauncherPrimaryWindow.HOME_SCREEN
                renderLauncherRows(choice)
            }
        }
        binding.rowLauncherSettings.setOnClickListener {
            LauncherSettingsDialogFragment().show(fragment.childFragmentManager, LauncherSettingsDialogFragment.TAG)
        }
        refreshState()
    }

    /**
     * S2381 / S3024: Re-reads the home role holding state and primary window selection.
     * Call from onResume and the role-request result callback.
     * When a direct role request is supported and no request is pending, if the role is not held
     * by this app, resets the component state via [LauncherRoleManager.disableModeForBackgroundRefresh]
     * and updates the selection so the user can re-attempt. Below API 29 (or when no role dialog is
     * available) the HOME component stays enabled so the system chooser can appear on next Home press.
     */
    fun refreshState() {
        if (!launcherModeContract.isAvailableInBuild) return
        coroutineScope.launch {
            val choice = withContext(ioDispatcher) {
                val state = launcherRoleManager.readState()
                val canAutoDisable = state.supportsDirectRoleRequest && state.modeEnabled
                if (canAutoDisable && !state.roleRequestPending && !state.homeRoleHeld) {
                    launcherRoleManager.disableModeForBackgroundRefresh()
                }
                launcherPrimaryWindowManager.getCurrentChoice()
            }
            binding.rowLauncherPrimaryWindow.setSelection(choices.indexOf(choice).coerceAtLeast(0))
            renderLauncherRows(choice)
        }
    }

    // The launcher-settings button only makes sense once desktop is active - keep it inert otherwise, and
    // say so: a disabled button cannot explain itself (S5319).
    private fun renderLauncherRows(choice: LauncherPrimaryWindow) {
        val launcherSettingsAvailable = choice != LauncherPrimaryWindow.RESOURCE_MANAGER
        binding.rowLauncherSettings.isEnabled = launcherSettingsAvailable
        val lines = buildList {
            if (nextStartNoteVisible) add(fragment.getString(R.string.launcher_primary_window_applies_next_start))
            if (!launcherSettingsAvailable) add(fragment.getString(R.string.launcher_settings_needs_desktop_hint))
        }
        binding.textLauncherPrimaryHint.text = lines.joinToString("\n")
        binding.textLauncherPrimaryHint.isVisible = lines.isNotEmpty()
    }

    /**
     * S1107: onboarding opt-in ("use as home screen") routes here - the finishing Welcome frame cannot
     * present the role dialog itself (ADR-2), so this non-finishing screen issues it.
     *
     * Two hazards, handled separately. Firing from an instance that is about to be destroyed makes the
     * system RequestRoleActivity resolve a null caller (device-verified 2026-07-18), which the settle delay
     * below avoids: a destroyed instance cancels its viewLifecycleScope, so only a survivor fires. And the
     * signal itself must not be carried by the Activity intent - four device runs lost it in four different
     * places - so it lives in [LauncherRoleManager] as a durable flag. That flag is also settled from
     * durable state on the next visit here, not from the dialog's result callback, which the role dialog's
     * task rebuild routinely destroys before it can arrive.
     */
    fun handleLauncherRoleDeepLink() {
        if (!launcherModeContract.isAvailableInBuild) return
        if (roleRequestScheduled) return
        roleRequestScheduled = true
        coroutineScope.launch {
            val pending = withContext(ioDispatcher) { launcherRoleManager.isRoleRequestPending() }
            if (!pending) {
                roleRequestScheduled = false
                return@launch
            }
            delay(STORM_SETTLE_DELAY_MS)
            val settledHost = fragment.activity ?: return@launch
            if (settledHost.isFinishing || settledHost.isDestroyed) return@launch
            val roleIntent = withContext(ioDispatcher) {
                launcherRoleManager.recordRoleRequestAttempt()
                launcherRoleManager.enableModeForRequest()
            }
            if (roleIntent != null) {
                launcherRoleLauncher.launch(roleIntent)
            } else {
                launcherRoleManager.openHomeChooser(settledHost)
            }
            revealEnableToggle()
        }
    }

    // Best-effort: expand the (default-collapsed) Interface section and scroll the control into view
    // so the returning user sees the control the deep-link acted on.
    private fun revealEnableToggle() {
        binding.headerInterface.setExpanded(true, notify = true)
        val target = binding.rowLauncherPrimaryWindow
        target.post {
            target.requestRectangleOnScreen(Rect(0, 0, target.width, target.height), false)
        }
    }

    private companion object {
        // Long enough that a to-be-destroyed instance is torn down (cancelling its request) before
        // firing, yet imperceptible for the one-shot onboarding hand-off. The observed storm destroyed
        // the launching instance ~86ms after launch; this leaves ample margin on slower devices.
        const val STORM_SETTLE_DELAY_MS = 600L
    }
}
