package com.sza.fastmediasorter.ui.applaunchpanel.edit

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.viewModels
import androidx.recyclerview.widget.GridLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.orientation.isWideLayout
import com.sza.fastmediasorter.core.panel.InternalRouteCatalog
import com.sza.fastmediasorter.core.ui.BaseActivity
import com.sza.fastmediasorter.databinding.ActivityEditAppLaunchPanelBinding
import com.sza.fastmediasorter.domain.model.APP_LAUNCH_PANEL_SLOT_COUNT
import com.sza.fastmediasorter.domain.model.AppLaunchPanelTileUi
import com.sza.fastmediasorter.ui.common.helpers.OneTimeHintIds
import com.sza.fastmediasorter.ui.common.helpers.OneTimeHintManager
import com.sza.fastmediasorter.ui.settings.SettingsActivity
import com.sza.fastmediasorter.util.showBoundToHost
import com.sza.fastmediasorter.utils.collectOnLifecycle
import dagger.hilt.android.AndroidEntryPoint

/**
 * Standalone Edit-panel screen: the user fills the fixed 15-slot grid and taps a filled tile to move,
 * replace or remove it (a removal can be undone). No business logic lives here - all mutations go through
 * [EditAppLaunchPanelViewModel] (Rule 3). Reached from the panel dialog's Edit affordance, or from one of
 * its empty slots, which also asks for that slot's add chooser (see [createIntent]).
 */
@AndroidEntryPoint
class EditAppLaunchPanelActivity : BaseActivity<ActivityEditAppLaunchPanelBinding>() {

    private val viewModel: EditAppLaunchPanelViewModel by viewModels()
    private val hintManager by lazy { OneTimeHintManager(this) }
    private lateinit var tileAdapter: EditAppLaunchPanelTileAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // A recreation must not reopen a chooser the user has already answered or dismissed.
        if (savedInstanceState != null) return
        val slot = intent.getIntExtra(EXTRA_ADD_TO_SLOT, NO_SLOT)
        if (slot in 0 until APP_LAUNCH_PANEL_SLOT_COUNT) runWhenViewsReady { showAddPathChooser(slot) }
    }

    override fun getViewBinding(): ActivityEditAppLaunchPanelBinding =
        ActivityEditAppLaunchPanelBinding.inflate(layoutInflater)

    override fun getInitialFocusView(): View = binding.recyclerView

    override fun getMouseScrollTargetView(): View = binding.recyclerView

    override fun setupViews() {
        binding.backButton.setOnClickListener { finish() }
        binding.resetButton.setOnClickListener { showResetConfirm() }
        hintManager.bind(
            hintId = OneTimeHintIds.EDIT_APP_LAUNCH_PANEL,
            container = binding.layoutEditHint,
            closeButton = binding.btnDismissEditHint,
            focusFallback = { binding.recyclerView },
        )
        binding.btnHelpHeader.setOnClickListener {
            com.sza.fastmediasorter.ui.common.help.HelpOpenManager.openIfPresent(
                this,
                "EditAppLaunchPanelActivity",
                null,
            )
        }

        tileAdapter = EditAppLaunchPanelTileAdapter(onTileClick = ::onTileClicked)
        val isWide = resources.configuration.isWideLayout()
        val spanCount = if (isWide) 5 else 3
        binding.recyclerView.layoutManager = GridLayoutManager(this, spanCount)
        binding.recyclerView.adapter = tileAdapter

        supportFragmentManager.setFragmentResultListener(
            AppPickerDialogFragment.RESULT_KEY, this
        ) { _, bundle ->
            val slot = bundle.getInt(AppPickerDialogFragment.RESULT_SLOT)
            val packageName = bundle.getString(AppPickerDialogFragment.RESULT_PACKAGE)
                ?: return@setFragmentResultListener
            viewModel.addAppToSlot(slot, packageName)
        }

        supportFragmentManager.setFragmentResultListener(
            InternalRoutePickerDialogFragment.RESULT_KEY, this
        ) { _, bundle ->
            val slot = bundle.getInt(InternalRoutePickerDialogFragment.RESULT_SLOT)
            val routeKey = bundle.getString(InternalRoutePickerDialogFragment.RESULT_ROUTE_KEY)
                ?: return@setFragmentResultListener
            viewModel.addInternalFeatureToSlot(slot, routeKey)
        }

        supportFragmentManager.setFragmentResultListener(
            OsShortcutPickerDialogFragment.RESULT_KEY, this
        ) { _, bundle ->
            val slot = bundle.getInt(OsShortcutPickerDialogFragment.RESULT_SLOT)
            val targetKey = bundle.getString(OsShortcutPickerDialogFragment.RESULT_TARGET_KEY)
                ?: return@setFragmentResultListener
            viewModel.addOsShortcutToSlot(slot, targetKey)
        }

        supportFragmentManager.setFragmentResultListener(
            ResourcePickerDialogFragment.RESULT_KEY, this
        ) { _, bundle ->
            val slot = bundle.getInt(ResourcePickerDialogFragment.RESULT_SLOT)
            val resourceId = bundle.getLong(ResourcePickerDialogFragment.RESULT_RESOURCE_ID)
            viewModel.addResourceToSlot(slot, resourceId)
        }
    }

    override fun observeData() {
        collectOnLifecycle(viewModel.tiles) { tiles -> tileAdapter.submit(tiles) }
        collectOnLifecycle(viewModel.switchedOffRoutePinned) { routeKey -> onSwitchedOffRoutePinned(routeKey) }
        collectOnLifecycle(viewModel.removedTiles) { removed -> offerUndo(removed) }
    }

    /**
     * The picker row promised "Off - tap to turn on", yet the panel draws a switched-off program as an
     * empty slot (S4828): say so and open the program's own setting, the hand-off the panel tile uses.
     */
    private fun onSwitchedOffRoutePinned(routeKey: String) {
        val route = InternalRouteCatalog.byKey(routeKey) ?: return
        val message = getString(R.string.program_guard_disabled_toast, getString(route.labelRes))
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        startActivity(route.settingsIntent?.invoke(this) ?: SettingsActivity.openProgramsSectionIntent(this))
    }

    // A tap on a filled tile shows its actions: going straight to the add flow replaced it unasked and
    // left Move and Remove behind a long press nobody could see (S5350).
    private fun onTileClicked(tile: AppLaunchPanelTileUi) {
        if (tile.isEmpty) showAddPathChooser(tile.slotIndex) else showTileActionMenu(tile)
    }

    /**
     * Four-path pre-step (strategic S0663 §6.4): the user picks a category, then the matching picker
     * opens for the same slot. FastMediaSorter feature and resource are distinct top-level paths, so
     * no secondary feature/resource sub-choice is needed.
     */
    private fun showAddPathChooser(slot: Int) {
        val paths = arrayOf(
            getString(R.string.app_launch_panel_path_external_app),
            getString(R.string.app_launch_panel_path_app_feature),
            getString(R.string.app_launch_panel_path_app_resource),
            getString(R.string.app_launch_panel_path_os_part),
        )
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.app_launch_panel_add_chooser_title)
            .setItems(paths) { dialog, which ->
                when (which) {
                    PATH_ANDROID_APP -> openAppPicker(slot)
                    PATH_APP_FEATURE -> openInternalRoutePicker(slot)
                    PATH_APP_RESOURCE -> openResourcePicker(slot)
                    PATH_OS_PART -> openOsShortcutPicker(slot)
                }
                dialog.dismiss()
            }
            .setNegativeButton(R.string.cancel, null)
            .showBoundToHost(this@EditAppLaunchPanelActivity)
    }

    private fun openAppPicker(slot: Int) {
        if (supportFragmentManager.findFragmentByTag(AppPickerDialogFragment.TAG) != null) return
        AppPickerDialogFragment.newInstance(slot)
            .show(supportFragmentManager, AppPickerDialogFragment.TAG)
    }

    private fun openInternalRoutePicker(slot: Int) {
        if (supportFragmentManager.findFragmentByTag(InternalRoutePickerDialogFragment.TAG) != null) return
        InternalRoutePickerDialogFragment.newInstance(slot)
            .show(supportFragmentManager, InternalRoutePickerDialogFragment.TAG)
    }

    private fun openOsShortcutPicker(slot: Int) {
        if (supportFragmentManager.findFragmentByTag(OsShortcutPickerDialogFragment.TAG) != null) return
        OsShortcutPickerDialogFragment.newInstance(slot)
            .show(supportFragmentManager, OsShortcutPickerDialogFragment.TAG)
    }

    private fun openResourcePicker(slot: Int) {
        if (supportFragmentManager.findFragmentByTag(ResourcePickerDialogFragment.TAG) != null) return
        ResourcePickerDialogFragment.newInstance(slot)
            .show(supportFragmentManager, ResourcePickerDialogFragment.TAG)
    }

    private fun showTileActionMenu(tile: AppLaunchPanelTileUi) {
        val actions = arrayOf(
            getString(R.string.app_launch_panel_action_move),
            getString(R.string.app_launch_panel_action_replace),
            getString(R.string.app_launch_panel_action_remove),
        )
        MaterialAlertDialogBuilder(this)
            .setTitle(tile.label)
            .setItems(actions) { dialog, which ->
                when (which) {
                    ACTION_MOVE -> showMoveTargetPicker(tile.slotIndex)
                    ACTION_REPLACE -> showAddPathChooser(tile.slotIndex)
                    ACTION_REMOVE -> viewModel.removeTile(tile.slotIndex, tile.label)
                }
                dialog.dismiss()
            }
            .setNegativeButton(R.string.cancel, null)
            .showBoundToHost(this@EditAppLaunchPanelActivity)
    }

    private fun offerUndo(removed: RemovedPanelTile) {
        val message = getString(R.string.app_launch_panel_removed, removed.label)
        Snackbar.make(binding.root, message, Snackbar.LENGTH_LONG)
            .setAction(R.string.undo) { viewModel.restoreTile(removed.tile) }
            .show()
    }

    /** Confirms before restoring the panel to its install-time default set (S0663). */
    private fun showResetConfirm() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.app_launch_panel_reset_confirm_title)
            .setMessage(R.string.app_launch_panel_reset_confirm_message)
            .setPositiveButton(R.string.app_launch_panel_reset) { dialog, _ ->
                viewModel.resetPanel()
                dialog.dismiss()
            }
            .setNegativeButton(R.string.cancel, null)
            .showBoundToHost(this@EditAppLaunchPanelActivity)
    }

    private fun showMoveTargetPicker(fromSlot: Int) {
        // Locked grid: moving means reassigning to another of the 15 fixed positions. Each row names its
        // occupant so the target is picked by content, not by counting cells; slot numbers are 1-based.
        val bySlot = viewModel.tiles.value.associateBy { it.slotIndex }
        val emptyLabel = getString(R.string.app_launch_panel_move_empty_slot)
        val slotLabels = Array(APP_LAUNCH_PANEL_SLOT_COUNT) { slot ->
            val occupant = bySlot[slot]?.takeUnless { it.isEmpty }?.label ?: emptyLabel
            "${slot + 1}. $occupant"
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.app_launch_panel_action_move)
            .setSingleChoiceItems(slotLabels, fromSlot) { dialog, which ->
                viewModel.moveTile(fromSlot, which)
                dialog.dismiss()
            }
            .setNegativeButton(R.string.cancel, null)
            .showBoundToHost(this@EditAppLaunchPanelActivity)
    }

    companion object {
        private const val EXTRA_ADD_TO_SLOT = "extra_add_to_slot"
        private const val NO_SLOT = -1

        private const val ACTION_MOVE = 0
        private const val ACTION_REPLACE = 1
        private const val ACTION_REMOVE = 2

        private const val PATH_ANDROID_APP = 0
        private const val PATH_APP_FEATURE = 1
        private const val PATH_APP_RESOURCE = 2
        private const val PATH_OS_PART = 3

        /** A non-null [addToSlot] opens the add chooser for that slot as soon as the screen is ready. */
        fun createIntent(context: Context, addToSlot: Int? = null): Intent =
            Intent(context, EditAppLaunchPanelActivity::class.java).apply {
                addToSlot?.let { putExtra(EXTRA_ADD_TO_SLOT, it) }
            }
    }
}
