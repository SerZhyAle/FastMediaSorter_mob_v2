package com.sza.fastmediasorter.ui.remotecontrol.helpers

import android.Manifest
import android.content.DialogInterface
import android.content.Intent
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
import com.sza.fastmediasorter.data.remotecontrol.RemoteControlDecisionStore
import com.sza.fastmediasorter.databinding.ActivityExternalControlBinding
import com.sza.fastmediasorter.domain.remotecontrol.RemoteAccessLevel
import com.sza.fastmediasorter.domain.remotecontrol.RemoteBulkAction
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandGrantTable
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandLogEntry
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandTableGroup
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandTableRow
import com.sza.fastmediasorter.domain.remotecontrol.RemoteControllerGrant
import com.sza.fastmediasorter.domain.remotecontrol.RemoteControllerKey
import com.sza.fastmediasorter.domain.remotecontrol.RemoteControllerTargetRef
import com.sza.fastmediasorter.domain.remotecontrol.RemoteGrantChangePlan
import com.sza.fastmediasorter.domain.remotecontrol.RemoteRiskClass
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbSpec
import com.sza.fastmediasorter.ui.common.widget.CollapsibleSectionHeader
import com.sza.fastmediasorter.ui.common.widget.CollapsibleSectionsManager
import com.sza.fastmediasorter.ui.exchange.ExchangeSignInActivity
import com.sza.fastmediasorter.ui.remotecontrol.ExternalControlActivity
import com.sza.fastmediasorter.ui.remotecontrol.ExternalControlPickerTarget
import com.sza.fastmediasorter.ui.remotecontrol.ExternalControlState
import com.sza.fastmediasorter.ui.remotecontrol.ExternalControlViewModel
import com.sza.fastmediasorter.ui.settings.SettingsActivity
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
    private val confirmedSingleRowClasses = HashMap<RemoteControllerKey, MutableSet<RemoteRiskClass>>()
    private var lastState = ExternalControlState()
    private var lastControllers = emptyList<RemoteControlController>()
    private var deviceNames: Map<String, String> = emptyMap()
    private var fullLog = false
    private var entries = emptyList<RemoteCommandLogEntry>()
    private var renderedCommands: List<RemoteVerbSpec>? = null
    private var lastHelpSection = SURFACE
    private var currentNewDeviceOffer: RemoteControlController? = null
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

    fun bind(
        openControllers: Boolean,
        targetsManager: ExternalControlTargetsManager,
        targetDeviceId: String? = null,
    ) {
        this.targetsManager = targetsManager
        val jumpToTarget = !targetDeviceId.isNullOrBlank()
        if (jumpToTarget) targetsManager.setPendingTargetDeviceId(targetDeviceId)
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
        binding.setFixedElementIds()
        bindHelpFocus()
        observe(openControllers || jumpToTarget)
        when {
            jumpToTarget -> {
                userSwitchedView = true
                applyView(RemoteControlDecisionStore.VIEW_CONTROL, persist = false)
            }
            openControllers -> {
                userSwitchedView = true
                applyView(RemoteControlDecisionStore.VIEW_THIS, persist = false)
                binding.externalControlScroll.post { revealControllers() }
            }
            else -> applyView(RemoteControlDecisionStore.VIEW_CONTROL, persist = false)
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
        // WINDOW.md 0.29: hide T2 and T3 in personal mode while keeping T5 visible.
        sections.externalControlControllers.isVisible = !showControl && !lastState.personalMode
        if (lastState.personalMode) {
            sections.externalControlWaiting.isVisible = false
        }
        sections.externalControlCommands.isVisible = !showControl
        sections.externalControlLog.isVisible = !showControl
        binding.textExternalControlViewState.isVisible = showControl
        val targetTab = if (showControl) TAB_CONTROL_INDEX else TAB_THIS_INDEX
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
        viewModel.refreshPersonalMode()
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
            updateControllersHeaderSummary(lastState, lastControllers)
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
        sections.rowExternalControlAskLockScreen.setOnCheckedChangeListener(viewModel::setAskLockScreen)
        ViewCompat.setAccessibilityHeading(sections.textExternalControlAsksTitle, true)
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
            currentNewDeviceOffer?.let { viewModel.dismissNewDeviceOffer(it.key) }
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
        val askToggle = sections.rowExternalControlAskLockScreen
        activity.collectOnLifecycle(viewModel.askLockScreen, block = askToggle::setCheckedSilently)
        activity.collectOnLifecycle(viewModel.askHistory, block = infoSection::renderAsks)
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
        val showThis = activeView == RemoteControlDecisionStore.VIEW_THIS
        sections.externalControlControllers.isVisible = showThis && !state.personalMode
        if (state.personalMode) {
            sections.externalControlWaiting.isVisible = false
        }
        sections.rowExternalControlListening.setCheckedSilently(state.listening)
        if (state.listening) {
            sections.rowExternalControlListening.setSubtitle(null)
        } else {
            sections.rowExternalControlListening.setSubtitle(R.string.external_control_switch_note)
        }
        val askWriteFailed = ExternalControlViewModel.ASK_LOCK_SCREEN in state.failedRows
        sections.textExternalControlWriteError.isVisible =
            askWriteFailed || ExternalControlViewModel.LISTENING in state.failedRows
        // A failed save leaves the stored value unchanged, so its flow never re-emits to undo the tap.
        if (askWriteFailed) {
            sections.rowExternalControlAskLockScreen.setCheckedSilently(viewModel.askLockScreen.value)
        }
        sections.layoutExternalControlRefusalOffer.isVisible = state.showRefusalOffer
        currentNewDeviceOffer = state.newDeviceOffer
        sections.layoutExternalControlNewDeviceOffer.isVisible = state.newDeviceOffer != null
        state.newDeviceOffer?.let { controller ->
            sections.textExternalControlNewDeviceOffer.text =
                activity.getString(R.string.external_control_new_device_prompt, controller.device.deviceName)
        }
        if (state.commands != renderedCommands) {
            renderedCommands = state.commands
            renderCommands(state.commands)
        }
        val nextNames = state.directory.controllers.associate { it.device.deviceId to it.device.deviceName }
        if (nextNames != deviceNames) {
            deviceNames = nextNames
            renderLog()
        }
        renderConnection(state)
        renderControllers(state)
    }

    private fun renderConnection(state: ExternalControlState) {
        val connection = ExternalControlConnectionPolicy.connection(state.listening, state.directory)
        stateSummaryText = activity.getString(connection.labelRes)
        sections.textExternalControlState.text = stateSummaryText
        sections.textExternalControlState.setContractElementId(connection.elementId)
        binding.textExternalControlViewState.text = stateSummaryText
        binding.textExternalControlViewState.setContractElementId(
            ExternalControlElementIds.VIEW_STATE.takeIf { connection.elementId != null },
        )
        if (!sections.headerExternalControlThis.isExpanded()) {
            sections.headerExternalControlThis.setSummary(stateSummaryText)
        }
        sections.textExternalControlReachability.isVisible =
            connection == ExternalControlConnection.READY || connection.needsExchange
        val signIn = state.directory.signInAgain.takeIf { connection == ExternalControlConnection.SIGN_IN_AGAIN }
        sections.btnExternalControlStateAction.isVisible = connection.needsExchange || signIn != null
        bindStateAction(signIn)
    }

    private fun bindStateAction(signIn: String?) {
        val action = sections.btnExternalControlStateAction
        if (signIn == null) {
            action.setText(R.string.external_control_open_exchange)
            action.setContractElementId(ExternalControlElementIds.OPEN_EXCHANGE)
        } else {
            action.setText(R.string.external_control_sign_in)
            action.setContractElementId(ExternalControlElementIds.SIGN_IN)
        }
        action.setOnClickListener {
            // Settings may or may not be open below this window, so it is reached by its own route; CLEAR_TOP returns
            // to the open one instead of stacking a second copy.
            val route = if (signIn == null) {
                SettingsActivity.openExchangeSectionIntent(activity).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
            } else {
                ExchangeSignInActivity.createIntent(activity, signIn, openMyDevicesOnSuccess = false)
            }
            activity.startActivity(route)
        }
    }

    private fun renderControllers(state: ExternalControlState) {
        val controllers = tableControllers(state)
        lastControllers = controllers
        val directory = state.directory

        val label = when {
            !state.listening -> R.string.external_control_t3_off
            controllers.isNotEmpty() -> null
            !directory.checked || !directory.driveChecked -> R.string.remote_control_controllers_loading
            directory.supported && !directory.reachable && directory.drive != DriveCarrierState.READY ->
                R.string.remote_control_controllers_failed
            directory.drive != DriveCarrierState.ABSENT -> R.string.external_control_t3_empty_channel
            else -> R.string.external_control_t3_empty
        }
        sections.textExternalControlControllers.isVisible = label != null
        label?.let(sections.textExternalControlControllers::setText)
        sections.textExternalControlControllers.setContractElementId(
            when (label) {
                R.string.external_control_t3_off -> ExternalControlElementIds.T3_OFF
                R.string.external_control_t3_empty -> ExternalControlElementIds.T3_EMPTY
                R.string.external_control_t3_empty_channel -> ExternalControlElementIds.T3_EMPTY_CHANNEL
                else -> null
            },
        )

        accessTableView.bind(
            AccessTableBindState(
                visible = state.listening && controllers.isNotEmpty(),
                controllers = controllers,
                grants = state.grants,
                commands = state.commands,
                newDeviceTemplates = state.newDeviceTemplates,
                activeTransports = ExternalControlGrantPlanHelper.activeTransports(state, controllers),
                pickerTarget = state.pickerTarget,
                undoState = state.undoState,
                saveFailed = state.tableSaveFailed,
            ),
        )
        binding.externalControlScroll.post {
            accessTableView.updateStickyHeader(binding.externalControlScroll)
        }
        updateControllersHeaderSummary(state, controllers)
    }

    private fun tableControllers(state: ExternalControlState): List<RemoteControlController> {
        val directory = state.directory
        // A restarting or broken subscribe stream reports no devices for a moment; keeping the last list
        // prevents the command access table from collapsing and throwing focus back to the top.
        val serverTransient = !directory.checked || (directory.supported && !directory.reachable)
        val transient = serverTransient || !directory.driveChecked
        return when {
            !state.listening -> emptyList()
            transient && directory.controllers.isEmpty() -> lastControllers
            else -> directory.controllers
        }
    }

    private fun updateControllersHeaderSummary(
        state: ExternalControlState,
        controllers: List<RemoteControlController>,
    ) {
        val summary = when {
            !state.listening -> activity.getString(R.string.external_control_t3_off)
            controllers.isEmpty() -> activity.getString(R.string.external_control_summary_count, 0)
            else -> {
                val grantsByKey = state.grants.associateBy(RemoteControllerGrant::key)
                val allowed = controllers.count { grantsByKey[it.key]?.isAllowed(state.commands) == true }
                val online = controllers.count { it.device.isOnline }
                activity.getString(R.string.external_control_summary_controllers, allowed, controllers.size, online)
            }
        }
        // Expanded, the body says the same: a second copy right above it reads as a stutter.
        val header = sections.headerExternalControlControllers
        header.setSummary(summary.takeUnless { header.isExpanded() })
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

    override fun onSelectPickerTarget(target: ExternalControlPickerTarget) {
        viewModel.selectPickerTarget(target)
    }

    override fun onSelectRow(row: RemoteCommandTableRow, level: RemoteAccessLevel) {
        val state = viewModel.state.value
        val controllers = tableControllers(state)
        val targets = targetControllers(state, controllers)
        val plan = if (state.pickerTarget is ExternalControlPickerTarget.NewDevices) {
            RemoteCommandGrantTable.planTemplateRowChange(
                row = row,
                targetLevel = level,
                transports = ExternalControlGrantPlanHelper.activeTransports(state, controllers),
                templatesByTransport = state.newDeviceTemplates,
                allSpecs = state.commands,
            )
        } else {
            RemoteCommandGrantTable.planRowChange(
                row = row,
                targetLevel = level,
                targetControllers = targets.map { RemoteControllerTargetRef(it.key, it.device.deviceName) },
                grantsByKey = state.grants.associateBy(RemoteControllerGrant::key),
                allSpecs = state.commands,
                isAllDevicesMode = state.pickerTarget is ExternalControlPickerTarget.AllDevices,
            )
        }
        val singleRowClass = if (state.pickerTarget is ExternalControlPickerTarget.Device) row.riskClass else null
        commitGrantPlan(plan, singleRowClass = singleRowClass, singleController = targets.singleOrNull())
    }

    override fun onSelectGroup(group: RemoteCommandTableGroup, level: RemoteAccessLevel) {
        val state = viewModel.state.value
        val controllers = tableControllers(state)
        val targets = targetControllers(state, controllers)
        val plan = if (state.pickerTarget is ExternalControlPickerTarget.NewDevices) {
            RemoteCommandGrantTable.planTemplateGroupChange(
                group = group,
                targetLevel = level,
                transports = ExternalControlGrantPlanHelper.activeTransports(state, controllers),
                templatesByTransport = state.newDeviceTemplates,
                allSpecs = state.commands,
            )
        } else {
            RemoteCommandGrantTable.planGroupChange(
                group = group,
                targetLevel = level,
                targetControllers = targets.map { RemoteControllerTargetRef(it.key, it.device.deviceName) },
                grantsByKey = state.grants.associateBy(RemoteControllerGrant::key),
                allSpecs = state.commands,
            )
        }
        commitGrantPlan(plan, singleRowClass = null, singleController = targets.singleOrNull())
    }

    override fun onBulkAction(action: RemoteBulkAction) {
        val state = viewModel.state.value
        val controllers = tableControllers(state)
        val transports = ExternalControlGrantPlanHelper.activeTransports(state, controllers)
        val effectivePlan = ExternalControlGrantPlanHelper.planBulkAction(action, state, controllers, transports)
        val singleController = state.selectedControllerKey?.let { key ->
            controllers.firstOrNull { it.key == key }
        }
        commitGrantPlan(effectivePlan, singleRowClass = null, singleController = singleController)
    }

    override fun onUndo() {
        viewModel.undoLastChange()
    }

    private fun targetControllers(
        state: ExternalControlState,
        controllers: List<RemoteControlController>,
    ): List<RemoteControlController> {
        val picked = state.selectedControllerKey ?: return controllers
        return controllers.filter { it.key == picked }
    }

    private fun commitGrantPlan(
        plan: RemoteGrantChangePlan,
        singleRowClass: RemoteRiskClass?,
        singleController: RemoteControlController?,
    ) {
        if (plan.changedCellCount == 0) return
        val state = viewModel.state.value
        val singleAct = !plan.isAllToAll &&
            singleRowClass != null &&
            singleController != null &&
            plan.affectedKeys.size == 1
        when {
            !plan.isAllToAll && plan.raisedNonSafeClasses.isEmpty() -> applyPlanWithNotifications(plan)
            singleAct -> {
                val controller = requireNotNull(singleController)
                val riskClass = requireNotNull(singleRowClass)
                if (confirmedSingleRowClasses[controller.key]?.contains(riskClass) == true) {
                    applyPlanWithNotifications(plan)
                } else {
                    confirmAlways(
                        activity.getString(R.string.external_control_always_body, controller.device.deviceName),
                        ExternalControlElementIds.ALWAYS_BODY,
                    ) {
                        confirmedSingleRowClasses.getOrPut(controller.key) { HashSet() }.add(riskClass)
                        applyPlanWithNotifications(plan)
                    }
                }
            }
            else -> {
                val confirmation = ExternalControlGrantPlanHelper.buildConfirmation(
                    context = activity,
                    state = state,
                    controllers = tableControllers(state),
                    plan = plan,
                    singleController = singleController,
                    onConfirm = { applyPlanWithNotifications(plan) },
                )
                confirmAlways(confirmation.message, confirmation.bodyId, confirmation.onConfirm)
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

    private fun confirmAlways(message: String, bodyId: String, allow: () -> Unit) {
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.external_control_always_title)
            .setMessage(message)
            .setNegativeButton(R.string.external_control_cancel, null)
            .setPositiveButton(R.string.external_control_always) { _, _ -> allow() }
            .showBoundTo(activity) ?: return
        dialog.setConfirmElementIds(ExternalControlElementIds.ALWAYS_TITLE, ExternalControlElementIds.ALWAYS, bodyId)
        dialog.getButton(DialogInterface.BUTTON_NEGATIVE)?.requestFocus()
    }

    private suspend fun renderPrompt(prompt: RemoteCommandConsentPrompt?) {
        val showPrompt = prompt != null && !lastState.personalMode
        sections.externalControlWaiting.isVisible = showPrompt
        if (!showPrompt || prompt == null) return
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
        const val TAB_CONTROL_INDEX = 0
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
