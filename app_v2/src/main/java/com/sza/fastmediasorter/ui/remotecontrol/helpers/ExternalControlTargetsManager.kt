package com.sza.fastmediasorter.ui.remotecontrol.helpers

import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.text.BidiFormatter
import androidx.core.view.isVisible
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.gson.JsonObject
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.ActivityExternalControlBinding
import com.sza.fastmediasorter.domain.model.ExchangeSealState
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandAnswer
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteSentCommand
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTargetVerb
import com.sza.fastmediasorter.ui.common.widget.CollapsibleSectionHeader
import com.sza.fastmediasorter.ui.common.widget.CollapsibleSectionsManager
import com.sza.fastmediasorter.ui.exchange.helpers.ExchangeMessageText
import com.sza.fastmediasorter.ui.remotecontrol.ExternalControlActivity
import com.sza.fastmediasorter.ui.remotecontrol.ExternalControlTargetsState
import com.sza.fastmediasorter.ui.remotecontrol.ExternalControlTargetsViewModel
import com.sza.fastmediasorter.ui.remotecontrol.TargetVerbKey
import com.sza.fastmediasorter.ui.settings.SettingsActivity
import com.sza.fastmediasorter.ui.settings.helpers.RemoteCommandLogText
import com.sza.fastmediasorter.util.showBoundTo
import com.sza.fastmediasorter.utils.collectOnLifecycle

/**
 * Renders the controller sections C1 to C3 (`view-control`) of the External control window
 * (REMOTE-CONTROL 0.20 rules 14, 18, 25; WINDOW.md 0.20 section 4).
 */
internal class ExternalControlTargetsManager(
    private val activity: ExternalControlActivity,
    private val binding: ActivityExternalControlBinding,
    private val viewModel: ExternalControlTargetsViewModel,
    private val collapsibleSections: CollapsibleSectionsManager,
) : ControlPanelListener {
    private val sections = binding.externalControlSections
    private val panelValues = object : ControlPanelValues {
        override fun read(verbName: String, arg: String): String? {
            val deviceId = lastState.session.pickedId ?: return null
            return viewModel.typedValue(TargetVerbKey(deviceId, verbName), arg)
        }

        override fun write(verbName: String, arg: String, value: String) {
            val deviceId = lastState.session.pickedId ?: return
            viewModel.type(TargetVerbKey(deviceId, verbName), arg, value)
        }
    }
    private val panelView = ExternalControlCommandPanelView(activity, panelValues, this)
    private val pickerAdapter = TargetPickerAdapter()

    private var lastState = ExternalControlTargetsState()
    private var lastTargets = emptyList<RemoteControlTarget>()
    private var spinnerTargets = emptyList<RemoteControlTarget>()
    private var updatingSpinner = false
    private var shownSent: List<RemoteSentCommand>? = null
    private var pendingTargetDeviceId: String? = null
    var onPanelAvailabilityChanged: ((Boolean) -> Unit)? = null

    fun setPendingTargetDeviceId(deviceId: String?) {
        pendingTargetDeviceId = deviceId?.takeIf(String::isNotBlank)
    }

    fun bind() {
        sections.externalControlTargetVerbRows.addView(panelView.root, LinearLayout.LayoutParams(MATCH, WRAP))
        setupPicker()
        bindSections()
        bindOpenExchange()
        activity.collectOnLifecycle(viewModel.state, block = ::render)
    }

    private fun bindOpenExchange() {
        val button = sections.btnExternalControlC1OpenExchange
        button.setContractElementId(ExternalControlElementIds.C1_OPEN_EXCHANGE)
        button.setOnClickListener {
            activity.startActivity(
                SettingsActivity.openExchangeSectionIntent(activity).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP),
            )
        }
    }

    fun onViewBecameActive() {
        val picked = lastTargets.firstOrNull { it.device.deviceId == lastState.session.pickedId } ?: return
        if (ExternalControlUiPolicy.isTargetPickable(picked)) {
            viewModel.refreshTarget(picked, currentLangTag())
        }
    }

    private fun setupPicker() {
        val spinner = sections.spinnerExternalControlTarget
        spinner.adapter = pickerAdapter
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (updatingSpinner) return
                val chosen = spinnerTargets.getOrNull(position) ?: return
                if (ExternalControlUiPolicy.isTargetPickable(chosen)) {
                    viewModel.pick(chosen, currentLangTag(), persistPick = true)
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
    }

    private fun bindSections() {
        collapsibleSections.register(
            header = sections.headerExternalControlTargets,
            container = sections.externalControlTargetsBody,
            key = KEY_TARGETS,
            defaultExpanded = true,
            persistState = true,
        ) { _ ->
            updateTargetsHeaderSummary(lastTargets)
        }
        bindTransientSection(sections.headerExternalControlTargetCommands, sections.externalControlTargetCommandsBody)
        // WINDOW.md 0.20 section 4 C3: "Collapsed when the window opens."
        collapsibleSections.register(
            header = sections.headerExternalControlSent,
            container = sections.externalControlSentRows,
            key = KEY_SENT,
            defaultExpanded = false,
            persistState = false,
        ) { _ ->
            updateSentHeaderSummary(lastState.sent)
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

    private fun render(state: ExternalControlTargetsState) {
        lastState = state
        renderTargets(state)
        renderChosen(state)
        renderSent(state.sent)
    }

    private fun renderTargets(state: ExternalControlTargetsState) {
        val directory = state.directory
        val transient = !directory.checked || !directory.reachable
        val targets = if (transient && directory.targets.isEmpty()) lastTargets else directory.targets
        lastTargets = targets

        val account = directory.controllerAccount
        val label = when {
            targets.isNotEmpty() -> null
            account == ControllerAccount.NONE_WITH_CHANNEL -> R.string.external_control_c1_no_account_channel
            account == ControllerAccount.NONE -> R.string.external_control_c1_no_account
            !directory.checked -> R.string.remote_control_controllers_loading
            directory.supported && !directory.reachable -> R.string.remote_control_controllers_failed
            else -> R.string.external_control_c1_empty
        }
        sections.textExternalControlTargets.isVisible = label != null
        label?.let(sections.textExternalControlTargets::setText)
        sections.textExternalControlTargets.setContractElementId(
            when (label) {
                R.string.external_control_c1_empty -> ExternalControlElementIds.C1_EMPTY
                R.string.external_control_c1_no_account -> ExternalControlElementIds.C1_NO_ACCOUNT
                R.string.external_control_c1_no_account_channel -> ExternalControlElementIds.C1_NO_ACCOUNT_CHANNEL
                else -> null
            },
        )
        sections.btnExternalControlC1OpenExchange.isVisible =
            targets.isEmpty() && account != ControllerAccount.IN_USE

        sections.spinnerExternalControlTarget.isVisible = targets.isNotEmpty()
        if (targets.isNotEmpty()) {
            bindPickerItems(targets, state)
        } else {
            sections.textExternalControlTargetStateLine.isVisible = false
        }
        updateTargetsHeaderSummary(targets)
    }

    private fun bindPickerItems(targets: List<RemoteControlTarget>, state: ExternalControlTargetsState) {
        val currentPicked = state.session.pickedId
        val requestedId = pendingTargetDeviceId
        val resolvedTarget = resolveSelectedTarget(targets, currentPicked, state.lastPickedTargetId, requestedId)
        val matchedRequested = requestedId != null && resolvedTarget?.device?.deviceId == requestedId
        if (matchedRequested) {
            pendingTargetDeviceId = null
            if (ExternalControlUiPolicy.isTargetPickable(requireNotNull(resolvedTarget))) {
                viewModel.pick(resolvedTarget, currentLangTag(), persistPick = true)
                revealTargetCommands()
            }
        } else if (requestedId != null && state.directory.checked && state.directory.driveChecked) {
            pendingTargetDeviceId = null
        } else if (resolvedTarget != null &&
            ExternalControlUiPolicy.isTargetPickable(resolvedTarget) &&
            resolvedTarget.device.deviceId != currentPicked
        ) {
            viewModel.pick(resolvedTarget, currentLangTag(), persistPick = false)
        }
        val selectedId = resolvedTarget?.device?.deviceId ?: currentPicked
        updatingSpinner = true
        spinnerTargets = targets
        pickerAdapter.replace(targets)
        val index = targets.indexOfFirst { it.device.deviceId == selectedId }.coerceAtLeast(0)
        sections.spinnerExternalControlTarget.setSelection(index, false)
        updatingSpinner = false
        renderC1StateLine(resolvedTarget, state)
    }

    private fun revealTargetCommands() {
        val header = sections.headerExternalControlTargetCommands
        header.setExpanded(true)
        binding.externalControlScroll.post {
            val bounds = android.graphics.Rect()
            header.getDrawingRect(bounds)
            binding.externalControlScroll.offsetDescendantRectToMyCoords(header, bounds)
            binding.externalControlScroll.scrollTo(0, bounds.top)
            header.requestFocus()
        }
    }

    private fun resolveSelectedTarget(
        targets: List<RemoteControlTarget>,
        currentPickedId: String?,
        rememberedId: String?,
        requestedId: String?,
    ): RemoteControlTarget? {
        val requested = requestedId?.let { id -> targets.firstOrNull { it.device.deviceId == id } }
        val current = targets.firstOrNull { it.device.deviceId == currentPickedId }
            ?.takeIf(ExternalControlUiPolicy::isTargetPickable)
        val remembered = targets.firstOrNull { it.device.deviceId == rememberedId }
            ?.takeIf(ExternalControlUiPolicy::isTargetPickable)
        return requested
            ?: current
            ?: remembered
            ?: targets.firstOrNull(ExternalControlUiPolicy::isTargetPickable)
            ?: targets.firstOrNull()
    }

    private fun renderC1StateLine(target: RemoteControlTarget?, state: ExternalControlTargetsState) {
        val view = sections.textExternalControlTargetStateLine
        if (target == null) {
            view.isVisible = false
            return
        }
        val line = when (target.sealState) {
            ExchangeSealState.KEY_CHANGED -> ExchangeMessageText.twoParts(
                activity,
                com.sza.fastmediasorter.domain.model.ExchangeMessage.KEY_CHANGED,
            )
            ExchangeSealState.E2E_MISSING -> ExchangeMessageText.twoParts(
                activity,
                com.sza.fastmediasorter.domain.model.ExchangeMessage.E2E_MISSING,
            )
            else -> ExternalControlStateLineFormatter.format(
                context = activity,
                status = state.session.statusAnswers[target.device.deviceId],
                exchangeStatus = state.session.exchangeStatusAnswers[target.device.deviceId],
                deviceStatus = state.session.deviceStatusAnswers[target.device.deviceId],
            )
        }
        view.isVisible = !line.isNullOrBlank()
        view.text = line.orEmpty()
    }

    private fun renderChosen(state: ExternalControlTargetsState) {
        val target = lastTargets.firstOrNull { it.device.deviceId == state.session.pickedId }
        val showPanel = target != null && ExternalControlUiPolicy.isTargetPickable(target)
        onPanelAvailabilityChanged?.invoke(showPanel)
        if (!showPanel || target == null) return

        val id = target.device.deviceId
        val program = RemoteDeviceWords.program(activity, target.device.product)
        val presence = RemoteDeviceWords.presence(activity, target.device)
        val transport = RemoteDeviceWords.transport(activity, target.transport)
        sections.textExternalControlTargetName.text = listOf(
            target.device.deviceName,
            program,
            presence,
            transport,
        ).joinToString(", ")

        val list = state.session.lists[id]
        val waiting = list == null || list.loading
        val line = if (waiting) {
            RemoteDeviceWords.waiting(activity, target.transport)
        } else {
            list?.failure?.let { RemoteTargetAnswerText.listText(activity, it, target.device.product) }
        }
        sections.textExternalControlTargetState.isVisible = line != null
        sections.textExternalControlTargetState.text = line.orEmpty()
        sections.textExternalControlTargetState.setContractElementId(
            if (waiting) {
                ExternalControlElementIds.waiting(target.transport)
            } else {
                ExternalControlElementIds.answer(VERB_COMMANDS)
            },
        )

        val verbs = list?.verbs.orEmpty()
        sections.headerExternalControlTargetCommands.setSummary(
            activity.getString(R.string.external_control_group_title_count, target.device.deviceName, verbs.size),
        )
        val deviceStatusData = state.session.deviceStatusAnswers[id]?.data
        val volumeData = state.session.volumeAnswers[id]?.data
        panelView.render(
            ControlPanelRenderState(
                deviceId = id,
                targetProgramName = program,
                targetProduct = target.device.product,
                verbs = verbs,
                powerCountdownActive = id in state.session.activePowerTargets,
                groupRuns = state.session.groupRuns,
                listAnswers = state.session.listAnswers,
                initialVolumePercent = ExternalControlStateLineFormatter.extractVolumePercent(
                    deviceStatusData,
                    volumeData,
                ),
                initialMuted = ExternalControlStateLineFormatter.extractMuted(volumeData),
            ),
        )
    }

    override fun onSendVerb(verb: RemoteTargetVerb, args: JsonObject, groupId: ControlPanelGroupId) {
        val target = lastTargets.firstOrNull { it.device.deviceId == lastState.session.pickedId } ?: return
        confirmThenSend(target, verb, args, groupId)
    }

    private fun confirmThenSend(
        target: RemoteControlTarget,
        verb: RemoteTargetVerb,
        args: JsonObject,
        groupId: ControlPanelGroupId,
    ) {
        val langTag = currentLangTag()
        val send = { viewModel.send(target, verb, args, groupId, langTag) }
        if (!verb.needsConfirm) {
            send()
            return
        }
        val action = ExternalControlPanelCatalog.captionText(activity, verb)
        val title = activity.getString(
            R.string.external_control_send_title_named,
            action,
            BidiFormatter.getInstance().unicodeWrap(target.device.deviceName),
        )
        val lines = ExternalControlPanelCatalog.confirmLines(activity, verb, args)
        val builder = MaterialAlertDialogBuilder(activity)
            .setTitle(title)
            .setNegativeButton(R.string.external_control_cancel, null)
            .setPositiveButton(R.string.external_control_send) { _, _ -> send() }
        if (lines.isNotEmpty()) builder.setView(confirmBody(builder.context, lines))
        val dialog = builder.showBoundTo(activity) ?: return
        dialog.setConfirmElementIds(ExternalControlElementIds.SEND_TITLE_NAMED, ExternalControlElementIds.SEND)
        dialog.getButton(DialogInterface.BUTTON_NEGATIVE)?.requestFocus()
    }

    // Each sentence is a text of its own, because the class line and the restart line are separate words of the
    // contract and one message view could carry only one id.
    private fun confirmBody(themed: Context, lines: List<ConfirmLine>): View {
        val column = LinearLayout(themed).apply {
            orientation = LinearLayout.VERTICAL
            val side = resources.getDimensionPixelSize(R.dimen.dialog_padding_large)
            setPadding(side, resources.getDimensionPixelSize(R.dimen.margin_small), side, 0)
        }
        lines.forEach { line ->
            column.addView(
                TextView(themed, null, com.google.android.material.R.attr.materialAlertDialogBodyTextStyle).apply {
                    text = line.text
                    setContractElementId(line.elementId)
                },
                LinearLayout.LayoutParams(MATCH, WRAP),
            )
        }
        return ScrollView(themed).apply { addView(column) }
    }

    private fun updateTargetsHeaderSummary(targets: List<RemoteControlTarget>) {
        val summary = if (targets.isEmpty()) {
            activity.getString(R.string.external_control_summary_count, 0)
        } else {
            val online = targets.count { it.device.isOnline }
            activity.getString(R.string.external_control_summary_targets_of, online, targets.size)
        }
        sections.headerExternalControlTargets.setSummary(summary)
    }

    private fun renderSent(sent: List<RemoteSentCommand>) {
        if (sent == shownSent) return
        shownSent = sent
        val container = sections.externalControlSentRows
        container.removeAllViews()
        if (sent.isEmpty()) {
            container.addSentLine(
                label = activity.getString(R.string.external_control_c3_empty),
                status = null,
                divider = false,
                elementId = ExternalControlElementIds.C3_EMPTY,
            )
        } else {
            val reversed = sent.asReversed()
            reversed.forEachIndexed { index, command ->
                container.addSentLine(
                    label = RemoteCommandLogText.sentLine(activity, command),
                    status = command.status,
                    divider = index > 0,
                )
            }
        }
        updateSentHeaderSummary(sent)
    }

    private fun updateSentHeaderSummary(sent: List<RemoteSentCommand>) {
        val header = sections.headerExternalControlSent
        if (header.isExpanded()) {
            val countText = if (sent.isEmpty()) {
                null
            } else {
                activity.getString(R.string.external_control_summary_count, sent.size)
            }
            header.setSummary(countText)
            return
        }
        val latest = sent.lastOrNull()
        val summary = if (latest == null) {
            activity.getString(R.string.external_control_c3_empty)
        } else {
            activity.getString(
                R.string.external_control_summary_count_preview,
                sent.size,
                RemoteCommandLogText.sentLine(activity, latest),
            )
        }
        header.setSummary(summary)
    }

    private fun LinearLayout.addSentLine(
        label: String,
        status: String?,
        divider: Boolean,
        elementId: String? = null,
    ) {
        val padV = activity.resources.getDimensionPixelSize(R.dimen.margin_small)
        if (divider) {
            addView(
                View(context).apply {
                    setBackgroundColor(
                        MaterialColors.getColor(this, com.google.android.material.R.attr.colorOutlineVariant),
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
                setContractElementId(elementId)
                when (status) {
                    RemoteCommandAnswer.STATUS_FAILED,
                    RemoteCommandAnswer.STATUS_REFUSED,
                    -> setTextColor(MaterialColors.getColor(this, androidx.appcompat.R.attr.colorError))
                }
            },
        )
    }

    private fun currentLangTag(): String =
        activity.resources.configuration.locales.get(0)?.toLanguageTag() ?: DEFAULT_LANG

    private inner class TargetPickerAdapter :
        ArrayAdapter<RemoteControlTarget>(activity, android.R.layout.simple_spinner_item, mutableListOf()) {

        init {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }

        fun replace(items: List<RemoteControlTarget>) {
            clear()
            addAll(items)
        }

        override fun areAllItemsEnabled(): Boolean = false

        override fun isEnabled(position: Int): Boolean {
            val target = getItem(position) ?: return false
            return ExternalControlUiPolicy.isTargetPickable(target)
        }

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view = super.getView(position, convertView, parent) as TextView
            bindItemText(view, getItem(position), enabled = true)
            view.setContractElementId(ExternalControlElementIds.device(position))
            return view
        }

        override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view = super.getDropDownView(position, convertView, parent) as TextView
            bindItemText(view, getItem(position), enabled = isEnabled(position))
            view.setContractElementId(ExternalControlElementIds.device(position))
            return view
        }

        private fun bindItemText(view: TextView, target: RemoteControlTarget?, enabled: Boolean) {
            if (target == null) return
            val program = RemoteDeviceWords.program(activity, target.device.product)
            val presence = RemoteDeviceWords.presence(activity, target.device)
            val transport = RemoteDeviceWords.transport(activity, target.transport)
            view.text = activity.getString(
                R.string.external_control_target_label,
                target.device.deviceName,
                program,
                presence,
                transport,
            )
            view.isEnabled = enabled
            view.alpha = if (enabled) 1f else DISABLED_ALPHA
        }
    }

    private companion object {
        const val KEY_TARGETS = "external_control__c1"
        const val KEY_SENT = "external_control__c3"
        const val DEFAULT_LANG = "en"
        const val VERB_COMMANDS = "commands"
        const val DISABLED_ALPHA = 0.45f
        const val MATCH = LinearLayout.LayoutParams.MATCH_PARENT
        const val WRAP = LinearLayout.LayoutParams.WRAP_CONTENT
    }
}
