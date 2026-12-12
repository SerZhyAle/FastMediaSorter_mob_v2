package com.sza.fastmediasorter.ui.remotecontrol.helpers

import android.Manifest
import android.content.DialogInterface
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.Build
import android.view.KeyEvent
import android.view.View
import android.view.ViewTreeObserver
import android.widget.LinearLayout
import android.widget.TextView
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
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.notification.RemoteCommandConsentPrompt
import com.sza.fastmediasorter.core.notification.externalControlLabel
import com.sza.fastmediasorter.databinding.ActivityExternalControlBinding
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandAnswer
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandLogEntry
import com.sza.fastmediasorter.domain.remotecontrol.RemoteConfirm
import com.sza.fastmediasorter.domain.remotecontrol.RemoteConsentMode
import com.sza.fastmediasorter.domain.remotecontrol.RemoteRiskClass
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbSpec
import com.sza.fastmediasorter.ui.common.widget.CollapsibleSectionHeader
import com.sza.fastmediasorter.ui.common.widget.CollapsibleSectionsManager
import com.sza.fastmediasorter.ui.exchange.ExchangeSignInActivity
import com.sza.fastmediasorter.ui.remotecontrol.ExternalControlActivity
import com.sza.fastmediasorter.ui.remotecontrol.ExternalControlState
import com.sza.fastmediasorter.ui.remotecontrol.ExternalControlViewModel
import com.sza.fastmediasorter.ui.settings.helpers.RemoteCommandLogText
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
) : RemoteControllerChoiceListener {
    private val sections = binding.externalControlSections
    private val deviceRows = LinkedHashMap<String, RemoteControllerRowView>()
    private var lastState = ExternalControlState()
    private var lastDevices = emptyList<SftpRendezvousDevice>()
    private var deviceNames: Map<String, String> = emptyMap()
    private var fullLog = false
    private var entries = emptyList<RemoteCommandLogEntry>()
    private var renderedCommands: List<RemoteVerbSpec>? = null
    private var lastHelpSection = SURFACE
    private var currentNewDeviceOffer: SftpRendezvousDevice? = null
    private var controllerFilter = ControllerFilterMode.ALL
    private var controllerQuery = ""
    private var stateSummaryText: String = ""

    private val controllerFilterBar = ExternalControlFilterBar(
        context = activity,
        onSelectOption = { id ->
            controllerFilter = ControllerFilterMode.entries.firstOrNull { it.name == id } ?: ControllerFilterMode.ALL
            renderControllers(lastState)
        },
        onQueryChanged = { query ->
            controllerQuery = query
            renderControllers(lastState)
        },
    )

    private val logBack = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            setFullLog(false)
            sections.btnExternalControlFullLog.requestFocus()
        }
    }

    fun bind(openControllers: Boolean) {
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.updatePadding(left = safe.left, top = safe.top, right = safe.right, bottom = safe.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(binding.root)
        binding.toolbar.setUpNavigation(activity)
        activity.onBackPressedDispatcher.addCallback(activity, logBack)
        sections.externalControlDeviceRows.minTileWidthDp = CONTROLLER_TILE_MIN_WIDTH_DP
        sections.externalControlDeviceRows.maxColumns = CONTROLLER_TILE_MAX_COLUMNS
        sections.externalControlControllersTools.addView(controllerFilterBar.root)
        sections.externalControlCommandRows.attachResponsiveColumns(TWO_COLUMN_MIN_WIDTH_DP, TWO_COLUMNS)
        bindSections()
        bindActions()
        bindHelpFocus()
        observe()
        if (openControllers) {
            binding.externalControlScroll.post { revealControllers() }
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
        sections.btnExternalControlAllowAll.setOnClickListener {
            viewModel.grantAll()
            ensureNotificationsForConsent()
        }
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

    private fun observe() {
        activity.collectOnLifecycle(viewModel.state, block = ::renderState)
        activity.collectOnLifecycle(viewModel.log) {
            entries = it
            renderLog()
        }
        activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.request.collectLatest(::renderPrompt)
            }
        }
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
        val directory = state.directory
        // A restarting or broken subscribe stream reports no devices for a moment; dropping every row then
        // collapses the scroll content and throws the reader back to the top of the form.
        val transient = !directory.checked || !directory.reachable
        val devices = when {
            !state.listening -> emptyList()
            transient && directory.devices.isEmpty() -> lastDevices
            else -> directory.devices
        }
        lastDevices = devices
        val grants = state.grants.associateBy { it.deviceId }
        val grantedIds = grants.keys
        sections.btnExternalControlAllowAll.isVisible = devices.any { it.deviceId !in grants }

        if (devices.size < ExternalControlUiPolicy.FILTER_BAR_MIN_DEVICES) {
            controllerFilter = ControllerFilterMode.ALL
            controllerQuery = ""
        }
        val filtered = ExternalControlUiPolicy.filterControllers(
            devices = devices,
            grantedIds = grantedIds,
            mode = controllerFilter,
            query = controllerQuery,
            programName = { product -> RemoteDeviceWords.program(activity, product) },
        )

        val label = when {
            !state.listening -> R.string.external_control_t3_off
            devices.isNotEmpty() && filtered.isEmpty() -> R.string.external_control_filter_empty
            devices.isNotEmpty() -> null
            !directory.checked -> R.string.remote_control_controllers_loading
            directory.supported && !directory.reachable -> R.string.remote_control_controllers_failed
            else -> R.string.external_control_t3_empty
        }
        sections.textExternalControlControllers.isVisible = label != null
        label?.let(sections.textExternalControlControllers::setText)

        val ids = filtered.mapTo(HashSet()) { it.deviceId }
        val container = sections.externalControlDeviceRows
        deviceRows.entries.removeAll { (id, row) ->
            (id !in ids).also { removed -> if (removed) container.removeView(row.root) }
        }
        filtered.forEachIndexed { index, device ->
            val id = device.deviceId
            val row = deviceRows.getOrPut(id) {
                RemoteControllerRowView(activity, id, this) { bindControllerFilterBar(devices, grantedIds) }
            }
            val currentIndex = container.indexOfChild(row.root)
            if (currentIndex != index) {
                if (currentIndex >= 0) container.removeViewAt(currentIndex)
                container.addView(row.root, index.coerceAtMost(container.childCount))
            }
            row.bind(device, grants[id], id in state.failedRows, state.commands)
        }
        bindControllerFilterBar(devices, grantedIds)
        updateControllersHeaderSummary(state, devices)
    }

    private fun bindControllerFilterBar(devices: List<SftpRendezvousDevice>, grantedIds: Set<String>) {
        val showChips = devices.size >= ExternalControlUiPolicy.FILTER_BAR_MIN_DEVICES
        val showSearch = devices.size >= ExternalControlUiPolicy.SEARCH_BAR_MIN_DEVICES
        val allowedCount = devices.count { it.deviceId in grantedIds }
        val onlineCount = devices.count { it.isOnline }
        val options = if (showChips) {
            listOf(
                FilterOption(
                    id = ControllerFilterMode.ALL.name,
                    label = activity.getString(R.string.external_control_filter_all, devices.size),
                    selected = controllerFilter == ControllerFilterMode.ALL,
                ),
                FilterOption(
                    id = ControllerFilterMode.ALLOWED.name,
                    label = activity.getString(R.string.external_control_filter_allowed, allowedCount),
                    selected = controllerFilter == ControllerFilterMode.ALLOWED,
                ),
                FilterOption(
                    id = ControllerFilterMode.ONLINE.name,
                    label = activity.getString(R.string.external_control_filter_online, onlineCount),
                    selected = controllerFilter == ControllerFilterMode.ONLINE,
                ),
            )
        } else {
            emptyList()
        }
        val anyCardExpanded = deviceRows.values.any { it.isCardExpanded() }
        val showBulkToggle = allowedCount >= BULK_TOGGLE_MIN_ALLOWED
        val actionLabel = when {
            !showBulkToggle -> null
            anyCardExpanded -> activity.getString(R.string.external_control_collapse_devices)
            else -> activity.getString(R.string.external_control_expand_allowed)
        }
        controllerFilterBar.bind(
            showChips = showChips,
            options = options,
            showSearch = showSearch,
            actionLabel = actionLabel,
            onAction = if (showBulkToggle) {
                {
                    if (anyCardExpanded) {
                        deviceRows.values.forEach { it.setCardExpanded(false) }
                    } else {
                        deviceRows.forEach { (id, row) -> row.setCardExpanded(id in grantedIds) }
                    }
                    bindControllerFilterBar(devices, grantedIds)
                }
            } else {
                null
            },
        )
    }

    private fun updateControllersHeaderSummary(state: ExternalControlState, devices: List<SftpRendezvousDevice>) {
        val summary = when {
            !state.listening -> activity.getString(R.string.external_control_t3_off)
            devices.isEmpty() -> activity.getString(R.string.external_control_summary_count, 0)
            else -> {
                val grantedIds = state.grants.mapTo(HashSet()) { it.deviceId }
                val allowed = devices.count { it.deviceId in grantedIds }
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

    override fun grant(deviceId: String, enabled: Boolean) {
        viewModel.setGranted(deviceId, enabled)
        if (enabled) ensureNotificationsForConsent()
    }

    override fun choose(deviceId: String, risk: RemoteRiskClass, mode: RemoteConsentMode?) {
        if (mode == RemoteConsentMode.ALWAYS && risk != RemoteRiskClass.SAFE) {
            val name = viewModel.state.value.directory.devices.firstOrNull { it.deviceId == deviceId }?.deviceName
                ?: return
            confirmAlways(name) { viewModel.setClass(deviceId, risk, mode) }
        } else {
            viewModel.setClass(deviceId, risk, mode)
            if (mode == RemoteConsentMode.ASK) ensureNotificationsForConsent()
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

    private fun confirmAlways(name: String, allow: () -> Unit) {
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.external_control_always_title)
            .setMessage(activity.getString(R.string.external_control_always_body, name))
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
        val target = sections.externalControlCommandRows
        target.removeAllViews()
        sections.headerExternalControlCommands.setSummary(
            activity.getString(R.string.external_control_summary_count, commands.size)
        )
        val marginSmall = activity.resources.getDimensionPixelSize(R.dimen.margin_small)
        val cardPad = activity.resources.getDimensionPixelSize(R.dimen.margin_medium)
        val strokePx = (CARD_STROKE_DP * activity.resources.displayMetrics.density).toInt().coerceAtLeast(1)

        ExternalControlUiPolicy.groupAcceptedCommands(commands).forEach { (riskClass, verbs) ->
            val card = MaterialCardView(activity).apply {
                radius = activity.resources.getDimension(R.dimen.card_corner_radius)
                cardElevation = 0f
                strokeWidth = strokePx
                strokeColor = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOutlineVariant)
                setContentPadding(cardPad, cardPad, cardPad, cardPad)
            }
            val list = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            val classTitle = activity.getString(riskClass.externalControlLabel())
            list.addView(
                TextView(activity).apply {
                    text = activity.getString(R.string.external_control_group_title_count, classTitle, verbs.size)
                    setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleSmall)
                    setTextColor(MaterialColors.getColor(this, androidx.appcompat.R.attr.colorPrimary))
                }
            )
            verbs.forEach { spec ->
                val summary = RemoteCommandLogText.summary(activity, spec.name, spec.summary)
                list.addView(
                    TextView(activity).apply {
                        text = summary
                        setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
                        setPadding(0, marginSmall, 0, 0)
                    }
                )
                if (spec.confirm == RemoteConfirm.DEVICE) {
                    list.addView(
                        TextView(activity).apply {
                            text = activity.getString(R.string.external_control_asks_here)
                            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
                            setTextColor(
                                MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant)
                            )
                        }
                    )
                }
            }
            card.addView(list)
            target.addView(
                card,
                LinearLayout.LayoutParams(MATCH, WRAP).apply { bottomMargin = marginSmall * DOUBLE_MARGIN },
            )
        }
    }

    private fun setFullLog(full: Boolean) {
        fullLog = full
        logBack.isEnabled = full
        sections.btnExternalControlFullLog.isVisible = !full
        renderLog()
    }

    private fun renderLog() {
        val container = sections.externalControlLogRows
        container.removeAllViews()
        val visible = if (fullLog) entries else entries.takeLast(RECENT_LIMIT)
        if (visible.isEmpty()) {
            container.addLogLine(activity.getString(R.string.external_control_t5_empty), status = null, divider = false)
        } else {
            val reversed = visible.asReversed()
            reversed.forEachIndexed { index, entry ->
                container.addLogLine(
                    label = RemoteCommandLogText.line(activity, entry, deviceNames),
                    status = entry.status,
                    divider = index > 0,
                )
            }
        }
        updateLogHeaderSummary()
    }

    private fun updateLogHeaderSummary() {
        val header = sections.headerExternalControlLog
        if (header.isExpanded()) {
            val countText = if (entries.isEmpty()) {
                null
            } else {
                activity.getString(R.string.external_control_summary_count, entries.size)
            }
            header.setSummary(countText)
            return
        }
        val latest = entries.lastOrNull()
        val summary = if (latest == null) {
            activity.getString(R.string.external_control_t5_empty)
        } else {
            activity.getString(
                R.string.external_control_summary_count_preview,
                entries.size,
                RemoteCommandLogText.line(activity, latest, deviceNames),
            )
        }
        header.setSummary(summary)
    }

    private fun LinearLayout.addLogLine(label: String, status: String?, divider: Boolean) {
        val padV = activity.resources.getDimensionPixelSize(R.dimen.margin_small)
        if (divider) {
            addView(
                View(context).apply {
                    setBackgroundColor(
                        MaterialColors.getColor(this, com.google.android.material.R.attr.colorOutlineVariant)
                    )
                },
                LinearLayout.LayoutParams(MATCH, 1),
            )
        }
        addView(
            TextView(context).apply {
                text = label
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
                setPadding(0, padV, 0, padV)
                when (status) {
                    RemoteCommandAnswer.STATUS_DONE, RemoteCommandAnswer.STATUS_ACCEPTED -> Unit
                    RemoteCommandAnswer.STATUS_FAILED,
                    RemoteCommandAnswer.STATUS_REFUSED,
                    RemoteCommandLogEntry.STATUS_SEALED_FAILED,
                    -> setTextColor(MaterialColors.getColor(this, androidx.appcompat.R.attr.colorError))
                }
            }
        )
    }

    private companion object {
        const val SURFACE = "ExternalControlActivity"
        const val KEY_THIS = "external_control__t1"
        const val KEY_CONTROLLERS = "external_control__t3"
        const val KEY_COMMANDS = "external_control__t4"
        const val KEY_LOG = "external_control__t5"
        const val SECOND_MS = 1_000L
        const val RECENT_LIMIT = 20
        const val CONTROLLER_TILE_MIN_WIDTH_DP = 220
        const val CONTROLLER_TILE_MAX_COLUMNS = 2
        const val BULK_TOGGLE_MIN_ALLOWED = 2
        const val TWO_COLUMNS = 2
        const val TWO_COLUMN_MIN_WIDTH_DP = 520
        const val CARD_STROKE_DP = 1
        const val DOUBLE_MARGIN = 2
        const val MATCH = LinearLayout.LayoutParams.MATCH_PARENT
        const val WRAP = LinearLayout.LayoutParams.WRAP_CONTENT
    }
}
