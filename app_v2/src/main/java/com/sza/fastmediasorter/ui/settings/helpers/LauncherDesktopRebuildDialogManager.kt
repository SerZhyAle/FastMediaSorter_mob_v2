package com.sza.fastmediasorter.ui.settings.helpers

import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.DialogLauncherDesktopRebuildBinding
import com.sza.fastmediasorter.domain.model.DeviceProfileType
import com.sza.fastmediasorter.ui.common.DeviceProfileUi
import com.sza.fastmediasorter.ui.dialog.DialogKeyboardDelegate
import com.sza.fastmediasorter.ui.settings.LauncherSettingsViewModel
import com.sza.fastmediasorter.util.showBoundTo
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Offers to rebuild the launcher desktop after the user changes the device type in General settings,
 * showing the same miniature first-screen preview as the reset dialog.
 */
class LauncherDesktopRebuildDialogManager(
    private val fragment: Fragment,
    private val launcherViewModel: LauncherSettingsViewModel,
) {

    private var showJob: Job? = null
    private var cleanupScrollHint: (() -> Unit)? = null

    /** Shows the rebuild confirmation dialog with preview for [newType]. */
    fun show(newType: DeviceProfileType) {
        showJob?.cancel()
        cleanupScrollHint?.invoke()
        cleanupScrollHint = null
        launcherViewModel.pendingRebuildType = newType
        val host = fragment.requireActivity()
        showJob = fragment.viewLifecycleOwner.lifecycleScope.launch {
            val presetDensity = launcherViewModel.presetDensityFactor(newType)
            val content = DialogLauncherDesktopRebuildBinding.inflate(fragment.layoutInflater)
            val typeTitle = fragment.getString(DeviceProfileUi.titleRes(newType))
            content.textRebuildMessage.text =
                fragment.getString(R.string.launcher_rebuild_desktop_message, typeTitle)

            val dialog = MaterialAlertDialogBuilder(
                fragment.requireContext(),
                R.style.ThemeOverlay_FastMediaSorter_MaterialAlertDialog_Destructive,
            )
                .setTitle(R.string.launcher_rebuild_desktop_heading)
                .setView(content.root)
                .setPositiveButton(R.string.launcher_rebuild_desktop_confirm) { _, _ ->
                    launcherViewModel.resetToDefaults(presetDensity, targetProfileType = null)
                }
                .setNegativeButton(R.string.launcher_rebuild_desktop_keep, null)
                .create()
            val detachScrollHint = bindPreviewScrollHint(
                scrollView = content.scrollRebuildContent,
                previewContainer = content.containerRebuildPreview,
                hintView = content.textRebuildScrollHint,
            )
            cleanupScrollHint = detachScrollHint
            dialog.setOnDismissListener {
                // A rotation dismisses the window too; only an answer forgets the offer.
                if (!host.isChangingConfigurations) launcherViewModel.pendingRebuildType = null
                detachScrollHint()
                if (cleanupScrollHint === detachScrollHint) {
                    cleanupScrollHint = null
                }
            }
            dialog.showBoundTo(fragment)
            DialogKeyboardDelegate.applyTo(dialog, onConfirm = { dialog.dismiss() })

            val freshLauncher = launcherViewModel.freshInstallLauncherSettings(newType)
            val geometry = resolveLauncherPreviewGeometry(
                fragment = fragment,
                launcher = freshLauncher,
                densityFactor = presetDensity,
            )
            val preview = launcherViewModel.buildStarterPreview(
                profile = newType,
                grid = geometry.grid,
                inputs = null,
                taskbarRows = geometry.taskbarRows,
                taskbarPlacement = geometry.taskbarPlacement,
            )
            if (dialog.isShowing && preview != null && preview.tiles.isNotEmpty()) {
                content.containerRebuildPreview.isVisible = true
                content.viewRebuildStarterPreview.setPreview(preview) {
                    content.containerRebuildPreview.isVisible = false
                    content.textRebuildScrollHint.isVisible = false
                }
                content.scrollRebuildContent.post {
                    content.textRebuildScrollHint.isVisible =
                        content.containerRebuildPreview.isVisible &&
                        content.scrollRebuildContent.canScrollVertically(1)
                }
            }
        }
    }

    /** Cancels any pending preview loading job when the fragment view is destroyed. */
    fun release() {
        showJob?.cancel()
        showJob = null
        cleanupScrollHint?.invoke()
        cleanupScrollHint = null
    }
}
