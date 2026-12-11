package com.sza.fastmediasorter.ui.remotecontrol.helpers

import android.content.DialogInterface
import android.graphics.Rect
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.isVisible
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.gson.JsonObject
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.notification.externalControlLabel
import com.sza.fastmediasorter.databinding.ActivityExternalControlBinding
import com.sza.fastmediasorter.domain.model.ExchangeMessage
import com.sza.fastmediasorter.domain.model.ExchangeSealState
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteSendOutcome
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteSentCommand
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTargetVerb
import com.sza.fastmediasorter.ui.exchange.helpers.ExchangeMessageText
import com.sza.fastmediasorter.ui.remotecontrol.ExternalControlActivity
import com.sza.fastmediasorter.ui.remotecontrol.ExternalControlTargetsState
import com.sza.fastmediasorter.ui.remotecontrol.ExternalControlTargetsViewModel
import com.sza.fastmediasorter.ui.remotecontrol.TargetVerbKey
import com.sza.fastmediasorter.ui.settings.helpers.RemoteCommandLogText
import com.sza.fastmediasorter.util.showBoundTo
import com.sza.fastmediasorter.utils.collectOnLifecycle

/** Renders the controller sections C1 to C3 below the target sections (REMOTE-CONTROL WINDOW.md section 4). */
internal class ExternalControlTargetsManager(
    private val activity: ExternalControlActivity,
    private val binding: ActivityExternalControlBinding,
    private val viewModel: ExternalControlTargetsViewModel,
) {
    private val sections = binding.externalControlSections
    private val targetRows = LinkedHashMap<String, RemoteTargetRowView>()
    private val verbRows = LinkedHashMap<String, RemoteTargetVerbRowView>()
    private var lastTargets = emptyList<RemoteControlTarget>()
    private var shownVerbs: Pair<String, List<RemoteTargetVerb>>? = null
    private var shownSent: List<RemoteSentCommand>? = null
    private var revealPicked = false

    fun bind() = activity.collectOnLifecycle(viewModel.state, block = ::render)

    private fun render(state: ExternalControlTargetsState) {
        renderTargets(state)
        renderChosen(state)
        renderSent(state.sent)
    }

    private fun renderTargets(state: ExternalControlTargetsState) {
        val directory = state.directory
        // A restarting stream reports nothing for a moment; dropping every row then would throw the reader to the top.
        val transient = !directory.checked || !directory.reachable
        val targets = if (transient && directory.targets.isEmpty()) lastTargets else directory.targets
        lastTargets = targets
        val label = when {
            targets.isNotEmpty() -> null
            !directory.checked -> R.string.remote_control_controllers_loading
            directory.supported && !directory.reachable -> R.string.remote_control_controllers_failed
            else -> R.string.external_control_c1_empty
        }
        sections.textExternalControlTargets.isVisible = label != null
        label?.let(sections.textExternalControlTargets::setText)

        val ids = targets.mapTo(HashSet()) { it.device.deviceId }
        val container = sections.externalControlTargetRows
        targetRows.entries.removeAll { (id, row) ->
            (id !in ids).also { removed -> if (removed) container.removeView(row.root) }
        }
        targets.forEach { target ->
            val id = target.device.deviceId
            val row = targetRows.getOrPut(id) { RemoteTargetRowView(activity).also { container.addView(it.root) } }
            row.bind(target, state.session.statusAnswers[id]) { pick(target) }
        }
    }

    private fun pick(target: RemoteControlTarget) {
        // Picking the shown device again changes no state, so nothing would render the reveal later.
        val shown = shownVerbs?.first == target.device.deviceId
        revealPicked = !shown
        viewModel.pick(target)
        if (shown) revealCommands()
    }

    private fun renderChosen(state: ExternalControlTargetsState) {
        val target = lastTargets.firstOrNull { it.device.deviceId == state.session.pickedId }
        sections.externalControlTargetCommands.isVisible = target != null
        if (target == null) return
        val id = target.device.deviceId
        val program = RemoteDeviceWords.program(activity, target.device.product)
        sections.textExternalControlTargetName.text = listOf(target.device.deviceName, program).joinToString(", ")
        val list = state.session.lists[id]
        val line = when {
            list == null || list.loading -> RemoteDeviceWords.waiting(activity, target.transport)
            else -> list.failure?.let { RemoteTargetAnswerText.text(activity, it) }
        }
        sections.textExternalControlTargetState.isVisible = line != null
        sections.textExternalControlTargetState.text = line.orEmpty()
        renderVerbs(target, list?.verbs.orEmpty())
        verbRows.forEach { (verb, row) -> row.bind(state.session.runs[TargetVerbKey(id, verb)]) }
        if (revealPicked) {
            revealPicked = false
            revealCommands()
        }
    }

    // Rows are rebuilt only for another device or another list, so an answer or presence change keeps focus.
    private fun renderVerbs(target: RemoteControlTarget, verbs: List<RemoteTargetVerb>) {
        val wanted = target.device.deviceId to verbs
        if (wanted == shownVerbs) return
        shownVerbs = wanted
        val container = sections.externalControlTargetVerbRows
        container.removeAllViews()
        verbRows.clear()
        verbs.forEach { verb ->
            val values = valuesFor(TargetVerbKey(target.device.deviceId, verb.name))
            val row = RemoteTargetVerbRowView(activity, verb, values) { chosen, args ->
                confirmThenSend(target.device.deviceId, chosen, args)
            }
            verbRows[verb.name] = row
            container.addView(row.root)
        }
    }

    private fun valuesFor(key: TargetVerbKey) = object : TargetVerbValues {
        override fun read(arg: String): String? = viewModel.typedValue(key, arg)

        override fun write(arg: String, value: String) = viewModel.type(key, arg, value)
    }

    private fun confirmThenSend(deviceId: String, verb: RemoteTargetVerb, args: JsonObject) {
        // The newest row of the device: its key or its entry may have changed since the verb row was built.
        val send = {
            lastTargets.firstOrNull { it.device.deviceId == deviceId }?.let { viewModel.send(it, verb, args) }
        }
        if (!verb.needsConfirm) {
            send()
            return
        }
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.external_control_send_title)
            .setNegativeButton(R.string.external_control_cancel, null)
            .setPositiveButton(R.string.external_control_send) { _, _ -> send() }
        verb.riskClass?.let { dialog.setMessage(it.externalControlLabel()) }
        dialog.showBoundTo(activity)?.getButton(DialogInterface.BUTTON_NEGATIVE)?.requestFocus()
    }

    private fun revealCommands() {
        val header = sections.headerExternalControlTargetCommands
        header.setExpanded(true)
        binding.externalControlScroll.post {
            val bounds = Rect()
            header.getDrawingRect(bounds)
            binding.externalControlScroll.offsetDescendantRectToMyCoords(header, bounds)
            binding.externalControlScroll.smoothScrollTo(0, bounds.top)
            header.requestFocus()
        }
    }

    private fun renderSent(sent: List<RemoteSentCommand>) {
        if (sent == shownSent) return
        shownSent = sent
        val container = sections.externalControlSentRows
        container.removeAllViews()
        val lines = sent.asReversed().map { RemoteCommandLogText.sentLine(activity, it) }
            .ifEmpty { listOf(activity.getString(R.string.external_control_c3_empty)) }
        lines.forEach { line ->
            container.addView(
                TextView(activity).apply {
                    text = line
                    setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
                }
            )
        }
    }
}

/** One row of C1: the device as a button, and under it why it cannot be asked or its last `status` answer. */
private class RemoteTargetRowView(private val activity: ExternalControlActivity) {
    val root = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private val button = MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle)
    private val note = TextView(activity)

    init {
        button.isAllCaps = false
        button.isFocusable = true
        root.addView(
            button,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
        )
        root.addView(note)
    }

    fun bind(target: RemoteControlTarget, status: RemoteSendOutcome.Answered?, onPick: () -> Unit) {
        val device = target.device
        button.text = activity.getString(
            R.string.external_control_target_label,
            RemoteDeviceWords.program(activity, device.product),
            device.deviceName,
            RemoteDeviceWords.presence(activity, device),
            RemoteDeviceWords.transport(activity, target.transport),
        )
        button.isEnabled = target.sealState == ExchangeSealState.TRUSTED
        button.setOnClickListener { onPick() }
        val line = when (target.sealState) {
            ExchangeSealState.TRUSTED -> status?.let { RemoteTargetAnswerText.text(activity, it) }
            ExchangeSealState.E2E_MISSING -> ExchangeMessageText.twoParts(activity, ExchangeMessage.E2E_MISSING)
            ExchangeSealState.KEY_CHANGED -> ExchangeMessageText.twoParts(activity, ExchangeMessage.KEY_CHANGED)
        }
        note.isVisible = line != null
        note.text = line.orEmpty()
    }
}
