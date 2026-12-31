package com.sza.fastmediasorter.ui.remotecontrol

import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.Menu
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.core.view.isVisible
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.ui.BaseActivity
import com.sza.fastmediasorter.databinding.ActivityExternalControlBinding
import com.sza.fastmediasorter.ui.common.help.HelpToolbarEntryManager
import com.sza.fastmediasorter.ui.common.widget.CollapsibleSectionsManager
import com.sza.fastmediasorter.ui.remotecontrol.helpers.ExternalControlScreenManager
import com.sza.fastmediasorter.ui.remotecontrol.helpers.ExternalControlTargetsManager
import dagger.hilt.android.AndroidEntryPoint

@AndroidEntryPoint
class ExternalControlActivity : BaseActivity<ActivityExternalControlBinding>() {
    private val viewModel: ExternalControlViewModel by viewModels()
    private val targetsViewModel: ExternalControlTargetsViewModel by viewModels()
    private var collapsibleSections: CollapsibleSectionsManager? = null
    private var screen: ExternalControlScreenManager? = null
    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        screen?.onNotificationPermissionResult(granted)
    }

    internal fun requestNotificationPermission() {
        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    override fun getViewBinding(): ActivityExternalControlBinding = ActivityExternalControlBinding.inflate(
        layoutInflater
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null && !openedByAction()) {
            intent.removeExtra(EXTRA_OPEN_CONTROLLERS)
            intent.removeExtra(EXTRA_TARGET_DEVICE_ID)
        }
    }

    override fun onResume() {
        super.onResume()
        screen?.onResume()
    }

    override fun onDestroy() {
        collapsibleSections?.clear()
        collapsibleSections = null
        super.onDestroy()
    }

    override fun setupViews() {
        setSupportActionBar(binding.toolbar)
        // Three toolbar actions leave a narrow phone too little room for a long localized title on one line.
        binding.toolbar.wrapTitle(TITLE_MAX_LINES)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        val sections = CollapsibleSectionsManager(this).also { manager ->
            manager.onAnyExpandedChanged = { binding.btnCollapseAllGroups.isVisible = it }
            manager.onAnyCollapsedChanged = { binding.btnExpandAllGroups.isVisible = it }
        }
        collapsibleSections = sections
        binding.btnCollapseAllGroups.setOnClickListener { sections.collapseAll() }
        binding.btnExpandAllGroups.setOnClickListener { sections.expandAll() }

        val targetsManager = ExternalControlTargetsManager(this, binding, targetsViewModel, sections)
        screen = ExternalControlScreenManager(this, binding, viewModel, sections).also { screenManager ->
            targetsManager.onPanelAvailabilityChanged = screenManager::syncTargetPanelVisibility
            targetsManager.bind()
            val openControllers = !openedByAction() && intent.getBooleanExtra(EXTRA_OPEN_CONTROLLERS, false)
            val targetDeviceId = if (openedByAction()) null else intent.getStringExtra(EXTRA_TARGET_DEVICE_ID)
            screenManager.bind(openControllers, targetsManager, targetDeviceId)
        }
    }

    // The action is open to every app on the device, so nothing that came with it is read.
    private fun openedByAction(): Boolean = intent.action == ACTION_OPEN_EXTERNAL_CONTROL

    override fun observeData() = Unit

    override fun getMouseScrollTargetView(): View = binding.externalControlScroll

    override fun getInitialFocusView(): View =
        screen?.initialFocusView() ?: binding.externalControlSections.headerExternalControlTargets

    override fun getHelpSurfaceId(): String = screen?.focusedHelpSurface() ?: "ExternalControlActivity"

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_help_action, menu)
        HelpToolbarEntryManager.tintHelpAction(binding.toolbar, menu)
        return true
    }

    override fun onSupportNavigateUp(): Boolean {
        onBackPressedDispatcher.onBackPressed()
        return true
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        screen?.handleKey(event) == true || super.dispatchKeyEvent(event)

    companion object {
        /**
         * Opens this window from outside the app (REMOTE-CONTROL 0.21, WINDOW.md section 2 item 9): no extras, no
         * result, no setting changed. The manifest filter spells the same string.
         */
        const val ACTION_OPEN_EXTERNAL_CONTROL = "com.sza.fastmediasorter.action.OPEN_EXTERNAL_CONTROL"

        private const val EXTRA_OPEN_CONTROLLERS = "open_controllers"
        const val EXTRA_TARGET_DEVICE_ID = "target_device_id"
        private const val TITLE_MAX_LINES = 2

        fun intent(
            context: Context,
            openControllers: Boolean = false,
            targetDeviceId: String? = null,
        ): Intent = Intent(context, ExternalControlActivity::class.java)
            .putExtra(EXTRA_OPEN_CONTROLLERS, openControllers)
            .apply {
                if (!targetDeviceId.isNullOrBlank()) putExtra(EXTRA_TARGET_DEVICE_ID, targetDeviceId)
            }
    }
}
