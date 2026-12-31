package com.sza.fastmediasorter.ui.launcher.menu

import android.app.Dialog
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.Window
import android.view.WindowManager
import androidx.coordinatorlayout.widget.CoordinatorLayout
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.fragment.app.activityViewModels
import androidx.fragment.app.setFragmentResultListener
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.capability.MediaCapabilities
import com.sza.fastmediasorter.core.launcher.LauncherRoleManager
import com.sza.fastmediasorter.core.panel.OsShortcutCatalog
import com.sza.fastmediasorter.core.screencapture.AccessibilityServiceControl
import com.sza.fastmediasorter.databinding.FragmentLauncherStartMenuBinding
import com.sza.fastmediasorter.domain.model.launcher.LauncherCellCommand
import com.sza.fastmediasorter.domain.model.launcher.LauncherResourceMode
import com.sza.fastmediasorter.ui.applaunchpanel.edit.ResourcePickerDialogFragment
import com.sza.fastmediasorter.ui.common.dialog.BaseAppBottomSheet
import com.sza.fastmediasorter.ui.exchange.MyDevicesActivity
import com.sza.fastmediasorter.ui.launcher.LauncherHomeActivity
import com.sza.fastmediasorter.ui.launcher.LauncherHomeViewModel
import com.sza.fastmediasorter.ui.launcher.helpers.LauncherModalSurfaceManager
import com.sza.fastmediasorter.ui.launcher.helpers.LauncherResourceCreateManager
import com.sza.fastmediasorter.ui.launcher.helpers.LauncherTaskbarEdge
import com.sza.fastmediasorter.ui.main.MainActivity
import com.sza.fastmediasorter.ui.remotecontrol.ExternalControlActivity
import com.sza.fastmediasorter.ui.settings.LauncherSettingsDialogFragment
import com.sza.fastmediasorter.ui.settings.SettingsActivity
import com.sza.fastmediasorter.util.showBoundTo
import com.sza.fastmediasorter.utils.setStatusBarHidden
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/**
 * S0404: the Start menu - the one place that reaches everything the desktop does not show: the app
 * itself, our resources, every installed app, Android settings, and the way out of launcher mode.
 */
@AndroidEntryPoint
class LauncherStartMenuFragment : BaseAppBottomSheet() {

    @Inject
    lateinit var roleManager: LauncherRoleManager

    @Inject
    lateinit var resourceCreateManager: LauncherResourceCreateManager

    @Inject
    lateinit var accessibilityServiceControl: AccessibilityServiceControl

    @Inject
    lateinit var mediaCapabilities: MediaCapabilities

    private val viewModel: LauncherHomeViewModel by activityViewModels()

    private var _binding: FragmentLauncherStartMenuBinding? = null
    private val binding get() = _binding!!

    // The exit dialog is the feature's escape hatch, so it must not survive its host: an Activity-recreating
    // config change (dark mode, locale, density - none of them in this Activity's configChanges) would leak
    // the window and leave the positive lambda holding a detached fragment (S0892 precedent).
    private var exitDialog: Dialog? = null

    // The base requires a result key; the Start menu never delivers one - its rows act directly.
    override val requestKey: String = START_MENU_REQUEST_KEY

    override val contentLayout: Int = R.layout.fragment_launcher_start_menu

    /**
     * S3244 quiz: the top-panel mode is an anchored Dialog (S1643), not a sheet - wrapping it in
     * the shell would give the pinned window an undraggable handle and a bottom inset. Only the
     * sheet mode uses the shell, so there it gains the handle, the bottom inset and the family
     * keyboard contract.
     */
    override val usesShell: Boolean
        get() = viewModel.taskbarEdge.value == LauncherTaskbarEdge.BOTTOM

    override fun bindContent(content: View) {
        _binding = FragmentLauncherStartMenuBinding.bind(content)
        // S3413: the shell's drag handle already pads the top edge; the layout's own top padding
        // exists for the handle-less top panel and doubled the gap above the first row in a sheet.
        if (usesShell) content.updatePadding(top = 0)
    }

    /**
     * S1643: the panel opens from the edge of the bar it belongs to (owner ruling, strategic §6 item 3).
     *
     * The bottom placement keeps the Material bottom sheet untouched, so that branch delegates upward
     * unchanged. The top placement gets a floating window pinned under the Start button instead: a sheet
     * anchored to the opposite screen edge would leave the menu as far from its own button as the layout
     * allows. S3523: a side placement reuses that window, pinned beside the button on the desktop side and
     * top-aligned with it.
     */
    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val edge = viewModel.taskbarEdge.value
        if (edge == LauncherTaskbarEdge.BOTTOM) {
            return super.onCreateDialog(savedInstanceState)
        }
        return Dialog(requireContext(), R.style.Theme_FastMediaSorter_Launcher_TopPanel).apply {
            window?.let { panel ->
                panel.setGravity(Gravity.TOP or if (edge == LauncherTaskbarEdge.RIGHT) Gravity.END else Gravity.START)
                panel.setLayout(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                )
                val anchor = startButtonBounds()
                panel.attributes = panel.attributes.apply {
                    when (edge) {
                        LauncherTaskbarEdge.LEFT -> {
                            x = anchor.right
                            y = anchor.top
                        }
                        // With END gravity the window's x offset counts from the right screen edge.
                        LauncherTaskbarEdge.RIGHT -> {
                            x = anchor.fromRight
                            y = anchor.top
                        }
                        else -> y = anchor.bottom
                    }
                }
            }
        }
    }

    /**
     * Window coordinates rather than a dimension sum: the bar's distance from the top edge depends on the
     * system inset the root applies and on whether the launcher's own status strip is shown above it, and
     * neither is knowable from resources alone. A missing anchor yields the top edge, which is where the
     * panel would sit anyway before the bar has been laid out.
     */
    private fun startButtonBounds(): StartButtonBounds {
        val anchor = activity?.findViewById<View>(R.id.btnStart) ?: return StartButtonBounds()
        val location = IntArray(2)
        anchor.getLocationInWindow(location)
        val windowWidth = anchor.rootView.width
        return StartButtonBounds(
            top = location[1],
            bottom = location[1] + anchor.height,
            right = location[0] + anchor.width,
            fromRight = (windowWidth - location[0]).coerceAtLeast(0),
        )
    }

    /** S3523: the Start button's edges in window coordinates; [fromRight] is its left edge measured from the right. */
    private data class StartButtonBounds(
        val top: Int = 0,
        val bottom: Int = 0,
        val right: Int = 0,
        val fromRight: Int = 0,
    )

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.rowOpenApp.setOnClickListener {
            startActivity(inOwnTask(Intent(requireContext(), MainActivity::class.java)))
            dismiss()
        }
        binding.rowResources.setOnClickListener { openResourcePicker() }
        binding.rowCreateResource.setOnClickListener {
            resourceCreateManager.startCreateResource(requireContext())
            dismiss()
        }
        binding.rowMyDevices.isVisible = mediaCapabilities.supportsLocalNetworkSources
        binding.rowMyDevices.setOnClickListener {
            startActivity(inOwnTask(Intent(requireContext(), MyDevicesActivity::class.java)))
            dismiss()
        }
        binding.rowExternalControl.isVisible = mediaCapabilities.supportsLocalNetworkSources
        binding.rowExternalControl.setOnClickListener {
            startActivity(inOwnTask(ExternalControlActivity.intent(requireContext())))
            dismiss()
        }
        binding.rowAllApps.setOnClickListener {
            LauncherModalSurfaceManager(parentFragmentManager).showAllApps()
            dismiss()
        }
        binding.rowAndroidSettings.setOnClickListener {
            viewModel.run(LauncherCellCommand.OsShortcut(OsShortcutCatalog.KEY_SETTINGS))
            dismiss()
        }
        binding.rowAppSettings.setOnClickListener {
            // S1088: plain app (FMS) settings; the launcher's own settings now have a dedicated row below.
            startActivity(inOwnTask(Intent(requireContext(), SettingsActivity::class.java)))
            dismiss()
        }
        binding.rowLauncherSettings.setOnClickListener {
            // S1088: the launcher's own settings dialog, opened in place without leaving the launcher. It
            // attaches to the activity FragmentManager, so dismissing this sheet does not take it down.
            LauncherSettingsDialogFragment().show(parentFragmentManager, LauncherSettingsDialogFragment.TAG)
            dismiss()
        }
        binding.rowEditDesktop.setOnClickListener {
            viewModel.setEditMode(true)
            dismiss()
        }
        // Hidden, not disabled: standard binds the No-Op control, so a flavor that cannot reach the
        // system power menu shows no dead row and GONE keeps both out of the D-pad traversal order
        // (owner ruling 2026-08-21).
        val powerMenuAvailable = accessibilityServiceControl.isServiceActive()
        binding.rowReboot.isVisible = powerMenuAvailable
        binding.rowShutdown.isVisible = powerMenuAvailable
        binding.rowReboot.setOnClickListener { confirmReboot() }
        binding.rowShutdown.setOnClickListener { confirmShutdown() }
        // Hidden on the in-app desktop: the app is not the device home screen there, so "exit launcher mode"
        // would open the system home chooser for a role this app never held. Open app and Back leave it.
        binding.rowExitMode.isVisible = (activity as? LauncherHomeActivity)?.isHomeSurface ?: true
        binding.rowExitMode.setOnClickListener { confirmExit() }

        listenForPickedResource()
    }

    /**
     * S2026: a launcher opens an app into its own task, never into the home task it is itself the root
     * of. Left in the home task, a player opened later down that stack is refused Picture-in-Picture by
     * the platform, which rejects it for home-type tasks. Pairs with LauncherHomeActivity's own
     * taskAffinity - the flag alone would still match the home task while both share one affinity.
     */
    private fun inOwnTask(intent: Intent): Intent = intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    override fun onStart() {
        super.onStart()
        keepStatusBarHidden()
        wrapPanelToContentWidth()
        capTopPanelToAvailableHeight()
        binding.rowOpenApp.requestFocus()
    }

    /**
     * The panel has a window of its own, which brings the system status bar back over the launcher's
     * strip unless that window asks for it to stay hidden too.
     */
    private fun keepStatusBarHidden() {
        if (!viewModel.replaceSystemStatusArea.value) return
        val panelWindow = dialog?.window ?: return
        WindowCompat.getInsetsController(panelWindow, panelWindow.decorView).systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        panelWindow.setStatusBarHidden(true)
    }

    /** Keeps the Start panel only as wide as its longest row in either taskbar placement. */
    private fun wrapPanelToContentWidth() {
        val currentDialog = dialog ?: return
        if (currentDialog is BottomSheetDialog) {
            currentDialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
                ?.updateLayoutParams<CoordinatorLayout.LayoutParams> {
                    width = WindowManager.LayoutParams.WRAP_CONTENT
                    gravity = Gravity.BOTTOM or Gravity.START
                }
            return
        }
        currentDialog.window?.let(::sizeTopPanelToContent)
    }

    /**
     * A WRAP_CONTENT floating window is first measured at the platform's preferred dialog width (320dp on
     * a phone), and a horizontal row of columns never reports that it is too small, so the second
     * landscape column was squeezed to a sliver. Measuring the rows here gives the window an exact width.
     */
    private fun sizeTopPanelToContent(panel: Window) {
        val content = _binding?.root ?: return
        content.measure(
            View.MeasureSpec.makeMeasureSpec(topPanelWidthLimit(panel.attributes.x), View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        panel.setLayout(content.measuredWidth, WindowManager.LayoutParams.WRAP_CONTENT)
    }

    /** The width left beside the panel's horizontal offset, inside the system bars and the cutout. */
    private fun topPanelWidthLimit(offsetX: Int): Int {
        val host = activity?.window?.decorView
        val windowWidth = host?.width?.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val insets = host?.let { ViewCompat.getRootWindowInsets(it) }
            ?.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
        val horizontalInsets = (insets?.left ?: 0) + (insets?.right ?: 0)
        return (windowWidth - offsetX - horizontalInsets).coerceAtLeast(0)
    }

    /**
     * S1643: the top panel is a floating window that wraps its rows and starts below the bar, so a menu
     * taller than what is left of the screen would be cut off at the bottom instead of scrolling - the
     * window's own height is measured against the whole display, not against the part below its offset.
     *
     * Capping the scroll container to that remainder gives it back the overflow to scroll (strategic §5.2),
     * and it only ever shrinks: a menu that already fits keeps wrapping its content.
     */
    private fun capTopPanelToAvailableHeight() {
        val attributes = (dialog?.window ?: return).attributes
        if (dialog is BottomSheetDialog) {
            return
        }
        val available = resources.displayMetrics.heightPixels - attributes.y
        binding.root.post {
            val root = _binding?.root ?: return@post
            if (available > 0 && root.height > available) {
                root.updateLayoutParams { height = available }
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        exitDialog?.dismiss()
        exitDialog = null
        powerDialog?.dismiss()
        powerDialog = null
        _binding = null
    }

    private fun openResourcePicker() {
        // The sheet stays touchable behind the picker, so a second tap must not stack a second instance.
        if (parentFragmentManager.findFragmentByTag(RESOURCE_PICKER_TAG) != null) return
        ResourcePickerDialogFragment.newInstance(RESOURCE_REQUEST_KEY)
            .show(parentFragmentManager, RESOURCE_PICKER_TAG)
    }

    private fun listenForPickedResource() {
        setFragmentResultListener(RESOURCE_REQUEST_KEY) { _, bundle ->
            val resourceId = bundle.getLong(ResourcePickerDialogFragment.RESULT_RESOURCE_ID, -1L)
            if (resourceId <= 0L) return@setFragmentResultListener
            viewModel.run(LauncherCellCommand.Resource(resourceId, LauncherResourceMode.BROWSE))
            dismiss()
        }
    }

    private fun confirmExit() {
        // Buttons are not styled here on purpose: the app theme's materialAlertDialogTheme maps
        // buttonBarPositive/NegativeButtonStyle to the S0538 DialogConfirm/DialogCancel pair, so a
        // per-call style would be exactly the drift that seam exists to prevent.
        exitDialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.launcher_menu_exit_confirm_title)
            .setMessage(R.string.launcher_menu_exit_confirm_message)
            .setPositiveButton(R.string.launcher_menu_exit_confirm_action) { _, _ ->
                val host = activity ?: return@setPositiveButton
                roleManager.disableMode()
                roleManager.openHomeChooser(host)
                dismiss()
            }
            .setNegativeButton(R.string.cancel, null)
            .showBoundTo(this@LauncherStartMenuFragment)
    }

    private var powerDialog: Dialog? = null

    private fun confirmReboot() {
        powerDialog?.dismiss()
        powerDialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.launcher_menu_reboot_confirm_title)
            .setMessage(R.string.launcher_menu_reboot_confirm_message)
            .setPositiveButton(R.string.launcher_menu_power_menu_action) { _, _ ->
                openSystemPowerMenu()
            }
            .setNegativeButton(R.string.cancel, null)
            .showBoundTo(this@LauncherStartMenuFragment)
    }

    private fun confirmShutdown() {
        powerDialog?.dismiss()
        powerDialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.launcher_menu_shutdown_confirm_title)
            .setMessage(R.string.launcher_menu_shutdown_confirm_message)
            .setPositiveButton(R.string.launcher_menu_power_menu_action) { _, _ ->
                openSystemPowerMenu()
            }
            .setNegativeButton(R.string.cancel, null)
            .showBoundTo(this@LauncherStartMenuFragment)
    }

    /**
     * The user can switch the service off between the row being drawn and the dialog being confirmed,
     * so a refused dispatch keeps the sheet open and names the one thing that fixes it instead of
     * falling back to a privileged path no unprivileged app is granted.
     */
    private fun openSystemPowerMenu() {
        val dispatched = accessibilityServiceControl.openPowerDialog()
        if (dispatched) {
            dismiss()
            return
        }
        Snackbar.make(
            binding.root,
            R.string.launcher_menu_power_menu_unavailable,
            Snackbar.LENGTH_LONG,
        ).show()
    }

    companion object {
        const val TAG = "launcher_start_menu"

        private const val START_MENU_REQUEST_KEY = "launcher_start_menu_result"
        private const val RESOURCE_REQUEST_KEY = "launcher_start_menu_resource"
        private const val RESOURCE_PICKER_TAG = "launcher_start_menu_resource_picker"
    }
}
