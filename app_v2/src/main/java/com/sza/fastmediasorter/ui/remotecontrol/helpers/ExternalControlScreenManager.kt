package com.sza.fastmediasorter.ui.remotecontrol.helpers

import android.Manifest
import android.content.DialogInterface
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.Build
import android.view.KeyEvent
import android.view.View
import android.view.ViewTreeObserver
import androidx.activity.OnBackPressedCallback
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnDetach
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.tabs.TabLayout
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.notification.RemoteCommandConsentPrompt
import com.sza.fastmediasorter.core.notification.externalControlLabel
import com.sza.fastmediasorter.data.remotecontrol.RemoteControlDecisionStore
import com.sza.fastmediasorter.databinding.ActivityExternalControlBinding
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.remotecontrol.RemoteAccessLevel
import com.sza.fastmediasorter.domain.remotecontrol.RemoteBulkAction
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandGrantTable
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandLogEntry
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandTableGroup
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandTableRow
import com.sza.fastmediasorter.domain.remotecontrol.RemoteGrantChangePlan
import com.sza.fastmediasorter.domain.remotecontrol.RemoteRiskClass
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbSpec
import com.sza.fastmediasorter.ui.common.widget.CollapsibleSectionHeader
import com.sza.fastmediasorter.ui.common.widget.CollapsibleSectionsManager
import com.sza.fastmediasorter.ui.exchange.ExchangeSignInActivity
import com.sza.fastmediasorter.ui.remotecontrol.ExternalControlActivity
import com.sza.fastmediasorter.ui.remotecontrol.ExternalControlState
import com.sza.fastmediasorter.ui.remotecontrol.ExternalControlViewModel
import com.sza.fastmediasorter.util.showBoundTo
import com.sza.fastmediasorter.utils.collectOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

internal class ExternalControlScreenManager(
    private val activity: ExternalControlActivity,
    private val binding: ActivityExternalControlBinding,
    private val viewModel: ExternalControlViewModel,
    private val collapsibleSections: CollapsibleSectionsManager,
) : ExternalControlAccessTableListener {
    private val sections = binding.externalControlSections
    private val accessTableView = ExternalControlAccessTableView(activity, this)
    private val infoSection = ExternalControlTargetInfoSection(activity, sections)
    private val confirmedSingleRowClasses = HashMap<String, MutableSet<RemoteRiskClass>>()
    private var lastState = ExternalControlState()
    private var lastDevices = emptyList<SftpRendezvousDevice>()
    private var deviceNames: Map<String, String> = emptyMap()
    private var fullLog = false
    private var entries = emptyList<RemoteCommandLogEntry>()
    private var renderedCommands: List<RemoteVerbSpec>? = null
    private var lastHelpSection = SURFACE
    private var currentNewDeviceOffer: SftpRendezvousDevice? = null
    private var stateSummaryText: String = ""
    private var activeView: String = RemoteControlDecisionStore.VIEW_CONTROL
    private var userSwitchedView = false
    private var targetsManager: ExternalControlTargetsManager? = null
    private var hasTargetPanel = false

    private val logBack = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            setFullLog(false)
            sections.btnExternalControlFullLog.requestFocus()
        }
    }

    fun bind(openControllers: Boolean, targetsManager: ExternalControlTargetsManager) {
        this.targetsManager = targetsManager
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.updatePadding(left = safe.left, top = safe.top, right = safe.right, bottom = safe.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(binding.root)
        binding.toolbar.setUpNavigation(activity)
        activity.onBackPressedDispatcher.addCallback(activity, logBack)
        sections.externalControlAccessTableContainer.addView(accessTableView.root)
        binding.externalControlScroll.setOnScrollChangeListener { _, _, _, _, _ ->
            accessTableView.updateStickyHeader(binding.externalControlScroll)
        }
        val commandRows = sections.externalControlCommandRows
        commandRows.columnCount = if (activity.resources.configuration.screenWidthDp >= TWO_COLUMN_MIN_WIDTH_DP) {
            TWO_COLUMNS
        } else {
            SINGLE_COLUMN
        }
        val layoutListener = View.OnLayoutChangeListener { view, left, _, right, _, _, _, _, _ ->
            val widthDp = (right - left) / view.resources.displayMetrics.density
            val columns = if (widthDp >= TWO_COLUMN_MIN_WIDTH_DP) TWO_COLUMNS else SINGLE_COLUMN
            if (commandRows.columnCount != columns) commandRows.columnCount = columns
        }
        commandRows.addOnLayoutChangeListener(layoutListener)
        commandRows.doOnDetach { commandRows.removeOnLayoutChangeListener(layoutListener) }
        bindTabs(openControllers)
        bindSections()
        bindActions()
        bindHelpFocus()
        observe(openControllers)
        if (openControllers) {
            userSwitchedView = true
            applyView(RemoteControlDecisionStore.VIEW_THIS, persist = false)
            binding.externalControlScroll.post { revealControllers() }
        } else {
            applyView(RemoteControlDecisionStore.VIEW_CONTROL, persist = false)
        }
    }

    private fun bindTabs(openControllers: Boolean) {
        val tabs = binding.tabExternalControlView
        val tabListener = object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                val view = if (tab.position == TAB_THIS_INDEX) {
                    RemoteControlDecisionStore.VIEW_THIS
                } else {
                    RemoteControlDecisionStore.VIEW_CONTROL
                }
                if (view != activeView) {
                    userSwitchedView = true
                    applyView(view, persist = true)
                }
            }

            override fun onTabUnselected(tab: TabLayout.Tab) = Unit

            override fun onTabReselected(tab: TabLayout.Tab) = Unit
        }
        tabs.addOnTabSelectedListener(tabListener)
        tabs.doOnDetach { tabs.removeOnTabSelectedListener(tabListener) }
        if (openControllers) tabs.getTabAt(TAB_THIS_INDEX)?.select()
    }

    private fun applyView(view: String, persist: Boolean) {
        activeView = view
        val showControl = view != RemoteControlDecisionStore.VIEW_THIS
        sections.externalControlTargets.isVisible = showControl
        sections.externalControlTargetCommands.isVisible = showControl && hasTargetPanel
        sections.externalControlSent.isVisible = showControl
        sections.externalControlThis.isVisible = !showControl
        sections.externalControlControllers.isVisible = !showControl
        sections.externalControlCommands.isVisible = !showControl
        sections.externalControlLog.isVisible = !showControl
        val targetTab = if (showControl) 0 else TAB_THIS_INDEX
        if (binding.tabExternalControlView.selectedTabPosition != targetTab) {
            binding.tabExternalControlView.getTabAt(targetTab)?.select()
        }
        if (persist) viewModel.setLastView(view)
        if (showControl) targetsManager?.onViewBecameActive()
    }

    fun initialFocusView(): View = if (activeView == RemoteControlDecisionStore.VIEW_CONTROL) {
        sections.headerExternalControlTargets
    } else {
        sections.rowExternalControlListening
    }

    fun onResume() {
        viewModel.refreshCommands()
        if (activeView == RemoteControlDecisionStore.VIEW_CONTROL) {
            targetsManager?.onViewBecameActive()
        }
    }

    private fun bindSections() {
        collapsibleSections.register(
            header = sections.headerExternalControlThis,
            container = sections.externalControlThisBody,
            key = KEY_THIS,
            defaultExpanded = true,
            persistState = true,
        ) { expanded ->
            sections.headerExternalControlThis.setSummary(if (expanded) null else stateSummaryText)
        }
        bindTransientSection(sections.headerExternalControlWaiting, sections.externalControlWaitingBody)
        collapsibleSections.register(
            header = sections.headerExternalControlControllers,
            container = sections.externalControlControllersBody,
            key = KEY_CONTROLLERS,
            defaultExpanded = true,
            persistState = true,
        ) { _ ->
            updateControllersHeaderSummary(lastState, lastDevices)
        }
        // WINDOW.md T4: "Collapsed when the window opens."
        collapsibleSections.register(
            header = sections.headerExternalControlCommands,
            container = sections.externalControlCommandRows,
            key = KEY_COMMANDS,
            defaultExpanded = false,
            persistState = false,
        )
        collapsibleSections.register(
            header = sections.headerExternalControlLog,
            container = sections.externalControlLogBody,
            key = KEY_LOG,
            defaultExpanded = false,
            persistState = true,
        ) { _ ->
            updateLogHeaderSummary()
        }
    }

    private fun bindTransientSection(header: CollapsibleSectionHeader, body: View) {
        header.setExpanded(true, notify = false)
        body.isVisible = true
        header.setOnExpandedChangeListener { expanded ->
            if (!expanded && body.hasFocus()) header.requestFocus()
            body.isVisible = expanded
        }
    }

    private fun bindActions() {
        sections.rowExternalControlListening.setOnCheckedChangeListener(viewModel::setListening)
        sections.btnExternalControlDecline.setOnClickListener { answer(accepted = false) }
        sections.btnExternalControlAllow.setOnClickListener { answer(accepted = true) }
        sections.btnExternalControlFullLog.setOnClickListener { setFullLog(true) }
        sections.btnExternalControlRefusalYes.setOnClickListener {
            viewModel.acceptRefusalOffer()
            ensureNotificationsForConsent()
        }
        sections.btnExternalControlRefusalNotNow.setOnClickListener { viewModel.dismissRefusalOffer() }
        sections.btnExternalControlNewDeviceYes.setOnClickListener {
            currentNewDeviceOffer?.let {
                viewModel.acceptNewDeviceOffer(it)
                ensureNotificationsForConsent()
            }
        }
        sections.btnExternalControlNewDeviceNotNow.setOnClickListener {
            currentNewDeviceOffer?.let { viewModel.dismissNewDeviceOffer(it.deviceId) }
        }
    }

    private fun bindHelpFocus() {
        val groups = mapOf(
            sections.externalControlThis to "$SURFACE.t1",
            sections.externalControlWaiting to "$SURFACE.t2",
            sections.externalControlControllers to "$SURFACE.t3",
            sections.externalControlCommands to "$SURFACE.t4",
            sections.externalControlLog to "$SURFACE.t5",
            sections.externalControlTargets to "$SURFACE.c1",
            sections.externalControlTargetCommands to "$SURFACE.c2",
            sections.externalControlSent to "$SURFACE.c3",
        )
        val listener = ViewTreeObserver.OnGlobalFocusChangeListener { _, focused ->
            groups.entries.firstOrNull { (group, _) -> containsFocus(group, focused) }
                ?.let { lastHelpSection = it.value }
        }
        binding.root.viewTreeObserver.addOnGlobalFocusChangeListener(listener)
        binding.root.doOnDetach { it.viewTreeObserver.removeOnGlobalFocusChangeListener(listener) }
    }

    private fun containsFocus(group: View, focus: View?): Boolean =
        generateSequence(focus) { it.parent as? View }.any { it === group }

    fun focusedHelpSurface(): String = lastHelpSection

    fun handleKey(event: KeyEvent): Boolean {
        val key = event.keyCode
        val inPrompt = viewModel.request.value != null &&
            containsFocus(sections.externalControlWaiting, activity.currentFocus)
        return when {
            inPrompt && (key == KeyEvent.KEYCODE_ENTER || key == KeyEvent.KEYCODE_ESCAPE) -> {
                if (event.action == KeyEvent.ACTION_UP) answer(accepted = false)
                true
            }
            key == KeyEvent.KEYCODE_ESCAPE -> {
                if (event.action == KeyEvent.ACTION_UP) activity.onBackPressedDispatcher.onBackPressed()
                true
            }
            else -> false
        }
    }

    private fun observe(openControllers: Boolean) {
        activity.collectOnLifecycle(viewModel.state, block = ::renderState)
        activity.collectOnLifecycle(viewModel.log) {
            entries = it
            renderLog()
        }
        activity.collectOnLifecycle(viewModel.lastView) { savedView ->
            if (!openControllers && !userSwitchedView) {
                applyView(savedView, persist = false)
            }
        }
        activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.request.collectLatest(::renderPrompt)
            }
        }
    }

    fun syncTargetPanelVisibility(visible: Boolean) {
        hasTargetPanel = visible
        sections.externalControlTargetCommands.isVisible =
            visible && activeView != RemoteControlDecisionStore.VIEW_THIS
    }

    private fun renderState(state: ExternalControlState) {
        lastState = state
        sections.rowExternalControlListening.setCheckedSilently(state.listening)
        if (state.listening) {
            sections.rowExternalControlListening.setSubtitle(null)
        } else {
            sections.rowExternalControlListening.setSubtitle(R.string.external_control_switch_note)
        }
        sections.textExternalControlWriteError.isVisible = ExternalControlViewModel.LISTENING in state.failedRows
        sections.layoutExternalControlRefusalOffer.isVisible = state.showRefusalOffer
        currentNewDeviceOffer = state.newDeviceOffer
        sections.layoutExternalControlNewDeviceOffer.isVisible = state.newDeviceOffer != null
        state.newDeviceOffer?.let { device ->
            sections.textExternalControlNewDeviceOffer.text =
                activity.getString(R.string.external_control_new_device_prompt, device.deviceName)
        }
        if (state.commands != renderedCommands) {
            renderedCommands = state.commands
            renderCommands(state.commands)
        }
        val nextNames = state.directory.devices.associate { it.deviceId to it.deviceName }
        if (nextNames != deviceNames) {
            deviceNames = nextNames
            renderLog()
        }
        renderConnection(state)
        renderControllers(state)
    }

    private fun renderConnection(state: ExternalControlState) {
        val directory = state.directory
        val action = sections.btnExternalControlStateAction
        val needsExchange = directory.checked && !directory.supported
        action.isVisible = state.listening && (needsExchange || directory.signInAgain != null)
        val label = when {
            !state.listening -> R.string.external_control_state_off
            !directory.checked && !directory.reachable -> R.string.remote_control_controllers_loading
            !directory.supported -> R.string.external_control_state_no_server
            directory.signInAgain != null -> R.string.external_control_state_sign_in
            !directory.reachable -> R.string.external_control_state_offline
            else -> R.string.external_control_state_ready
        }
        stateSummaryText = activity.getString(label)
        sections.textExternalControlState.text = stateSummaryText
        if (!sections.headerExternalControlThis.isExpanded()) {
            sections.headerExternalControlThis.setSummary(stateSummaryText)
        }
        sections.textExternalControlReachability.isVisible = state.listening &&
            (label == R.string.external_control_state_ready || label == R.string.external_control_state_no_server)
        val signIn = directory.signInAgain
        if (signIn == null) {
            action.setText(R.string.external_control_open_exchange)
            action.setOnClickListener { activity.finish() }
        } else {
            action.setText(R.string.external_control_sign_in)
            action.setOnClickListener {
                activity.startActivity(
                    ExchangeSignInActivity.createIntent(activity, signIn, openMyDevicesOnSuccess = false)
                )
            }
        }
    }

    private fun renderControllers(state: ExternalControlState) {
        val devices = tableDevices(state)
        lastDevices = devices
        val directory = state.directory

        val label = when {
            !state.listening -> R.string.external_control_t3_off
            devices.isNotEmpty() -> null
            !directory.checked -> R.string.remote_control_controllers_loading
            directory.supported && !directory.reachable -> R.string.remote_control_controllers_failed
            else -> R.string.external_control_t3_empty
        }
        sections.textExternalControlControllers.isVisible = label != null
        label?.let(sections.textExternalControlControllers::setText)

        accessTableView.bind(
            visible = state.listening && devices.isNotEmpty(),
            devices = devices,
            grants = state.grants,
            commands = state.commands,
            selectedDeviceId = state.selectedDeviceId,
            undoState = state.undoState,
            saveFailed = state.tableSaveFailed,
        )
        binding.externalControlScroll.post {
            accessTableView.updateStickyHeader(binding.externalControlScroll)
        }
        updateControllersHeaderSummary(state, devices)
    }

    private fun tableDevices(state: ExternalControlState): List<SftpRendezvousDevice> {
        val directory = state.directory
        // A restarting or broken subscribe stream reports no devices for a moment; keeping the last list
        // prevents the command access table from collapsing and throwing focus back to the top.
        val transient = !directory.checked || !directory.reachable
        return when {
            !state.listening -> emptyList()
            transient && directory.devices.isEmpty() -> lastDevices
            else -> directory.devices
        }
    }

    private fun updateControllersHeaderSummary(state: ExternalControlState, devices: List<SftpRendezvousDevice>) {
        val summary = when {
            !state.listening -> activity.getString(R.string.external_control_t3_off)
            devices.isEmpty() -> activity.getString(R.string.external_control_summary_count, 0)
            else -> {
                val grantsById = state.grants.associateBy { it.deviceId }
                val allowed = devices.count { grantsById[it.deviceId]?.isAllowed(state.commands) == true }
                val online = devices.count { it.isOnline }
                activity.getString(R.string.external_control_summary_controllers, allowed, devices.size, online)
            }
        }
        sections.headerExternalControlControllers.setSummary(summary)
    }

    private fun revealControllers() {
        val header = sections.headerExternalControlControllers
        header.setExpanded(true)
        binding.externalControlScroll.post {
            val bounds = Rect()
            header.getDrawingRect(bounds)
            binding.externalControlScroll.offsetDescendantRectToMyCoords(header, bounds)
            binding.externalControlScroll.scrollTo(0, bounds.top)
            header.requestFocus()
        }
    }

    override fun onSelectDevice(deviceId: String?) {
        viewModel.selectDevice(deviceId)
    }

    override fun onSelectRow(row: RemoteCommandTableRow, level: RemoteAccessLevel) {
        val state = viewModel.state.value
        val devices = tableDevices(state)
        val targets = targetDevices(state, devices)
        val plan = RemoteCommandGrantTable.planRowChange(
            row = row,
            targetLevel = level,
            targetDevices = targets.map { it.deviceId to it.deviceName },
            grantsById = state.grants.associateBy { it.deviceId },
            allSpecs = state.commands,
            isAllDevicesMode = state.selectedDeviceId == null,
        )
        val singleRowClass = if (state.selectedDeviceId != null) row.riskClass else null
        commitGrantPlan(plan, singleRowClass = singleRowClass, singleDevice = targets.singleOrNull())
    }

    override fun onSelectGroup(group: RemoteCommandTableGroup, level: RemoteAccessLevel) {
        val state = viewModel.state.value
        val devices = tableDevices(state)
        val targets = targetDevices(state, devices)
        val plan = RemoteCommandGrantTable.planGroupChange(
            group = group,
            targetLevel = level,
            targetDevices = targets.map { it.deviceId to it.deviceName },
            grantsById = state.grants.associateBy { it.deviceId },
            allSpecs = state.commands,
        )
        commitGrantPlan(plan, singleRowClass = null, singleDevice = targets.singleOrNull())
    }

    override fun onBulkAction(action: RemoteBulkAction) {
        val state = viewModel.state.value
        val devices = tableDevices(state)
        val groups = RemoteCommandGrantTable.buildGroups(state.commands)
        val plan = RemoteCommandGrantTable.planBulkAction(
            action = action,
            groups = groups,
            selectedDeviceId = state.selectedDeviceId,
            allDevices = devices.map { it.deviceId to it.deviceName },
            grantsById = state.grants.associateBy { it.deviceId },
            allSpecs = state.commands,
        )
        val singleDevice = state.selectedDeviceId?.let { id -> devices.firstOrNull { it.deviceId == id } }
        commitGrantPlan(plan, singleRowClass = null, singleDevice = singleDevice)
    }

    override fun onUndo() {
        viewModel.undoLastChange()
    }

    private fun targetDevices(
        state: ExternalControlState,
        devices: List<SftpRendezvousDevice>,
    ): List<SftpRendezvousDevice> {
        val picked = state.selectedDeviceId ?: return devices
        return devices.filter { it.deviceId == picked }
    }

    private fun commitGrantPlan(
        plan: RemoteGrantChangePlan,
        singleRowClass: RemoteRiskClass?,
        singleDevice: SftpRendezvousDevice?,
    ) {
        if (plan.changedCellCount == 0) return
        val singleAct = singleRowClass != null && singleDevice != null && plan.affectedDeviceIds.size == 1
        when {
            plan.raisedNonSafeClasses.isEmpty() -> applyPlanWithNotifications(plan)
            singleAct -> {
                val device = requireNotNull(singleDevice)
                val riskClass = requireNotNull(singleRowClass)
                if (confirmedSingleRowClasses[device.deviceId]?.contains(riskClass) == true) {
                    applyPlanWithNotifications(plan)
                } else {
                    confirmAlways(
                        activity.getString(R.string.external_control_always_body, device.deviceName),
                    ) {
                        confirmedSingleRowClasses.getOrPut(device.deviceId) { HashSet() }.add(riskClass)
                        applyPlanWithNotifications(plan)
                    }
                }
            }
            else -> {
                val state = viewModel.state.value
                val allDevices = tableDevices(state)
                val who = if (
                    state.selectedDeviceId == null ||
                    singleDevice == null ||
                    plan.affectedDeviceIds.any { it != singleDevice.deviceId }
                ) {
                    activity.getString(R.string.external_control_all_devices, allDevices.size)
                } else {
                    singleDevice.deviceName
                }
                val classNames = plan.raisedNonSafeClasses.joinToString(", ") {
                    activity.getString(it.externalControlLabel())
                }
                confirmAlways(
                    activity.getString(R.string.external_control_bulk_always_body, who, classNames),
                ) {
                    applyPlanWithNotifications(plan)
                }
            }
        }
    }

    private fun applyPlanWithNotifications(plan: RemoteGrantChangePlan) {
        viewModel.applyGrantPlan(plan)
        if (plan.updates.any { update -> update.changes.values.any { it == RemoteAccessLevel.ASK } }) {
            ensureNotificationsForConsent()
        }
    }

    fun onNotificationPermissionResult(granted: Boolean) {
        if (!granted || !NotificationManagerCompat.from(activity).areNotificationsEnabled()) {
            showNotificationsOffNotice()
        }
    }

    private fun ensureNotificationsForConsent() {
        if (NotificationManagerCompat.from(activity).areNotificationsEnabled()) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(activity, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            activity.requestNotificationPermission()
            return
        }
        showNotificationsOffNotice()
    }

    private fun showNotificationsOffNotice() {
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.external_control_notifications_off_title)
            .setMessage(R.string.external_control_notifications_off_body)
            .setPositiveButton(R.string.ok, null)
            .showBoundTo(activity)
    }

    private fun confirmAlways(message: String, allow: () -> Unit) {
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.external_control_always_title)
            .setMessage(message)
            .setNegativeButton(R.string.external_control_cancel, null)
            .setPositiveButton(R.string.external_control_always) { _, _ -> allow() }
            .showBoundTo(activity)
            ?.getButton(DialogInterface.BUTTON_NEGATIVE)
            ?.requestFocus()
    }

    private suspend fun renderPrompt(prompt: RemoteCommandConsentPrompt?) {
        sections.externalControlWaiting.isVisible = prompt != null
        if (prompt == null) return
        sections.headerExternalControlWaiting.setExpanded(true)
        sections.textExternalControlPrompt.text = prompt.title
        sections.textExternalControlDescription.text = prompt.description
        sections.textExternalControlKind.text = prompt.kind
        if (!binding.root.isInTouchMode) sections.btnExternalControlDecline.requestFocus()
        var remaining = prompt.remainingMillis()
        while (remaining > 0) {
            val seconds = TimeUnit.MILLISECONDS.toSeconds(remaining + SECOND_MS - 1)
            sections.textExternalControlCountdown.text =
                activity.getString(R.string.external_control_prompt_countdown, seconds)
            delay((remaining - (seconds - 1) * SECOND_MS).coerceAtLeast(1L))
            remaining = prompt.remainingMillis()
        }
    }

    private fun answer(accepted: Boolean) {
        viewModel.request.value?.let { viewModel.answer(it.key, accepted) }
    }

    private fun renderCommands(commands: List<RemoteVerbSpec>) {
        infoSection.renderCommands(commands)
    }

    private fun setFullLog(full: Boolean) {
        fullLog = full
        logBack.isEnabled = full
        sections.btnExternalControlFullLog.isVisible = !full
        renderLog()
    }

    private fun renderLog() {
        infoSection.renderLog(entries, deviceNames, fullLog)
    }

    private fun updateLogHeaderSummary() {
        infoSection.updateLogHeaderSummary(entries, deviceNames)
    }

    private companion object {
        const val SURFACE = "ExternalControlActivity"
        const val TAB_THIS_INDEX = 1
        const val KEY_THIS = "external_control__t1"
        const val KEY_CONTROLLERS = "external_control__t3"
        const val KEY_COMMANDS = "external_control__t4"
        const val KEY_LOG = "external_control__t5"
        const val SECOND_MS = 1_000L
        const val SINGLE_COLUMN = 1
        const val TWO_COLUMNS = 2
        const val TWO_COLUMN_MIN_WIDTH_DP = 520
    }
}
