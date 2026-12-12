package com.sza.fastmediasorter.ui.remotecontrol.helpers

import android.content.DialogInterface
import android.graphics.Rect
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.text.BidiFormatter
import androidx.core.view.OneShotPreDrawListener
import androidx.core.view.isVisible
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.gson.JsonObject
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.databinding.ActivityExternalControlBinding
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandAnswer
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteSentCommand
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTargetVerb
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTransport
import com.sza.fastmediasorter.ui.common.widget.CollapsibleSectionHeader
import com.sza.fastmediasorter.ui.common.widget.CollapsibleSectionsManager
import com.sza.fastmediasorter.ui.common.widget.ColumnFlowLayout
import com.sza.fastmediasorter.ui.remotecontrol.ExternalControlActivity
import com.sza.fastmediasorter.ui.remotecontrol.ExternalControlTargetsState
import com.sza.fastmediasorter.ui.remotecontrol.ExternalControlTargetsViewModel
import com.sza.fastmediasorter.ui.remotecontrol.TargetVerbKey
import com.sza.fastmediasorter.ui.remotecontrol.TargetVerbRun
import com.sza.fastmediasorter.ui.settings.helpers.RemoteCommandLogText
import com.sza.fastmediasorter.util.showBoundTo
import com.sza.fastmediasorter.utils.collectOnLifecycle

/** Renders the controller sections C1 to C3 below the target sections (REMOTE-CONTROL WINDOW.md section 4). */
internal class ExternalControlTargetsManager(
    private val activity: ExternalControlActivity,
    private val binding: ActivityExternalControlBinding,
    private val viewModel: ExternalControlTargetsViewModel,
    private val collapsibleSections: CollapsibleSectionsManager,
) {
    private val sections = binding.externalControlSections
    private val targetTiles = LinkedHashMap<String, RemoteTargetTileView>()
    private val verbRows = LinkedHashMap<String, RemoteTargetVerbRowView>()
    private var lastState = ExternalControlTargetsState()
    private var lastTargets = emptyList<RemoteControlTarget>()
    private var shownVerbs: Pair<String, List<RemoteTargetVerb>>? = null
    private var shownSent: List<RemoteSentCommand>? = null
    private var revealPicked = false
    private var revealOnVerbsLoaded: String? = null
    private var targetFilter = TargetFilterMode.ALL
    private var targetQuery = ""

    private val targetFilterBar = ExternalControlFilterBar(
        context = activity,
        onSelectOption = { id ->
            targetFilter = TargetFilterMode.entries.firstOrNull { it.name == id } ?: TargetFilterMode.ALL
            renderTargets(lastState)
        },
        onQueryChanged = { query ->
            targetQuery = query
            renderTargets(lastState)
        },
    )

    fun bind() {
        sections.externalControlTargetRows.minTileWidthDp = TARGET_TILE_MIN_WIDTH_DP
        sections.externalControlTargetRows.maxColumns = TARGET_TILE_MAX_COLUMNS
        sections.externalControlTargetsTools.addView(targetFilterBar.root)
        bindSections()
        activity.collectOnLifecycle(viewModel.state, block = ::render)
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
        collapsibleSections.register(
            header = sections.headerExternalControlSent,
            container = sections.externalControlSentRows,
            key = KEY_SENT,
            defaultExpanded = false,
            persistState = true,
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
        // A restarting stream reports nothing for a moment; dropping every row then would throw the reader to the top.
        val transient = !directory.checked || !directory.reachable
        val targets = if (transient && directory.targets.isEmpty()) lastTargets else directory.targets
        lastTargets = targets

        if (targets.size < ExternalControlUiPolicy.FILTER_BAR_MIN_DEVICES) {
            targetFilter = TargetFilterMode.ALL
            targetQuery = ""
        }
        val filtered = ExternalControlUiPolicy.filterTargets(
            targets = targets,
            mode = targetFilter,
            query = targetQuery,
            programName = { product -> RemoteDeviceWords.program(activity, product) },
        )

        val label = when {
            targets.isNotEmpty() && filtered.isEmpty() -> R.string.external_control_filter_empty
            targets.isNotEmpty() -> null
            !directory.checked -> R.string.remote_control_controllers_loading
            directory.supported && !directory.reachable -> R.string.remote_control_controllers_failed
            else -> R.string.external_control_c1_empty
        }
        sections.textExternalControlTargets.isVisible = label != null
        label?.let(sections.textExternalControlTargets::setText)

        bindTargetFilterBar(targets)

        val ids = filtered.mapTo(HashSet()) { it.device.deviceId }
        val container = sections.externalControlTargetRows
        targetTiles.entries.removeAll { (id, tile) ->
            (id !in ids).also { removed -> if (removed) container.removeView(tile.root) }
        }
        val pickedId = state.session.pickedId
        filtered.forEachIndexed { index, target ->
            val id = target.device.deviceId
            val tile = targetTiles.getOrPut(id) { RemoteTargetTileView(activity) }
            val currentIndex = container.indexOfChild(tile.root)
            if (currentIndex != index) {
                if (currentIndex >= 0) container.removeViewAt(currentIndex)
                container.addView(tile.root, index.coerceAtMost(container.childCount))
            }
            tile.bind(target, state.session.statusAnswers[id], selected = id == pickedId) { pick(target) }
        }
        updateTargetsHeaderSummary(targets)
    }

    private fun bindTargetFilterBar(targets: List<RemoteControlTarget>) {
        val showChips = targets.size >= ExternalControlUiPolicy.FILTER_BAR_MIN_DEVICES
        val showSearch = targets.size >= ExternalControlUiPolicy.SEARCH_BAR_MIN_DEVICES
        val options = if (showChips) {
            val onlineCount = targets.count { it.device.isOnline }
            val serverCount = targets.count { it.transport == RemoteTransport.SERVER }
            val driveCount = targets.count { it.transport == RemoteTransport.VIA_GD }
            buildList {
                add(
                    FilterOption(
                        id = TargetFilterMode.ALL.name,
                        label = activity.getString(R.string.external_control_filter_all, targets.size),
                        selected = targetFilter == TargetFilterMode.ALL,
                    )
                )
                add(
                    FilterOption(
                        id = TargetFilterMode.ONLINE.name,
                        label = activity.getString(R.string.external_control_filter_online, onlineCount),
                        selected = targetFilter == TargetFilterMode.ONLINE,
                    )
                )
                if (serverCount > 0 && driveCount > 0) {
                    add(
                        FilterOption(
                            id = TargetFilterMode.SERVER.name,
                            label = activity.getString(
                                R.string.external_control_filter_transport,
                                RemoteDeviceWords.transport(activity, RemoteTransport.SERVER),
                                serverCount,
                            ),
                            selected = targetFilter == TargetFilterMode.SERVER,
                        )
                    )
                    add(
                        FilterOption(
                            id = TargetFilterMode.DRIVE.name,
                            label = activity.getString(
                                R.string.external_control_filter_transport,
                                RemoteDeviceWords.transport(activity, RemoteTransport.VIA_GD),
                                driveCount,
                            ),
                            selected = targetFilter == TargetFilterMode.DRIVE,
                        )
                    )
                }
            }
        } else {
            emptyList()
        }
        targetFilterBar.bind(showChips = showChips, options = options, showSearch = showSearch)
    }

    private fun updateTargetsHeaderSummary(targets: List<RemoteControlTarget>) {
        val summary = if (targets.isEmpty()) {
            activity.getString(R.string.external_control_summary_count, 0)
        } else {
            val online = targets.count { it.device.isOnline }
            activity.getString(R.string.external_control_summary_targets, online, targets.size)
        }
        sections.headerExternalControlTargets.setSummary(summary)
    }

    private fun pick(target: RemoteControlTarget) {
        val id = target.device.deviceId
        // Picking the shown device again changes no state, so nothing would render the reveal later.
        val shown = shownVerbs?.first == id && shownVerbs?.second?.isNotEmpty() == true
        revealPicked = !shown
        revealOnVerbsLoaded = if (shown) null else id
        viewModel.pick(target)
        if (shown) revealCommands()
    }

    private fun renderChosen(state: ExternalControlTargetsState) {
        val target = lastTargets.firstOrNull { it.device.deviceId == state.session.pickedId }
        sections.externalControlTargetCommands.isVisible = target != null
        if (target == null) return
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
        val verbs = ExternalControlUiPolicy.visibleTargetVerbs(list?.verbs.orEmpty())
        sections.headerExternalControlTargetCommands.setSummary(
            activity.getString(R.string.external_control_group_title_count, target.device.deviceName, verbs.size)
        )
        val line = when {
            list == null || list.loading -> RemoteDeviceWords.waiting(activity, target.transport)
            else -> list.failure?.let { RemoteTargetAnswerText.text(activity, it, target.device.product) }
        }
        sections.textExternalControlTargetState.isVisible = line != null
        sections.textExternalControlTargetState.text = line.orEmpty()
        renderVerbs(target, verbs, state.session.runs)
        verbRows.forEach { (verb, row) -> row.bind(state.session.runs[TargetVerbKey(id, verb)]) }
        val loadedAfterPick = revealOnVerbsLoaded == id && verbs.isNotEmpty()
        if (loadedAfterPick) revealOnVerbsLoaded = null
        if (revealPicked || loadedAfterPick) {
            revealPicked = false
            revealCommands()
        }
    }

    // Rows are rebuilt only for another device or another list, so an answer or presence change keeps focus.
    private fun renderVerbs(
        target: RemoteControlTarget,
        verbs: List<RemoteTargetVerb>,
        runs: Map<TargetVerbKey, TargetVerbRun>,
    ) {
        val wanted = target.device.deviceId to verbs
        if (wanted == shownVerbs) return
        shownVerbs = wanted
        val container = sections.externalControlTargetVerbRows
        container.removeAllViews()
        verbRows.clear()
        if (verbs.isEmpty()) return

        if (verbs.size < ExternalControlUiPolicy.VERB_GROUP_MIN_COUNT) {
            val flow = createResponsiveVerbFlow()
            verbs.forEach { verb -> flow.addView(buildVerbCard(target, verb), verbCardLayoutParams()) }
            container.addView(flow, LinearLayout.LayoutParams(MATCH, WRAP))
        } else {
            renderGroupedVerbs(container, target, verbs, runs)
        }
    }

    private fun renderGroupedVerbs(
        container: LinearLayout,
        target: RemoteControlTarget,
        verbs: List<RemoteTargetVerb>,
        runs: Map<TargetVerbKey, TargetVerbRun>,
    ) {
        val marginSmall = activity.resources.getDimensionPixelSize(R.dimen.margin_small)
        val strokePx = (CARD_STROKE_DP * activity.resources.displayMetrics.density).toInt().coerceAtLeast(1)
        ExternalControlUiPolicy.groupTargetVerbs(verbs).forEach { group ->
            val groupCard = MaterialCardView(activity).apply {
                radius = activity.resources.getDimension(R.dimen.card_corner_radius)
                cardElevation = 0f
                strokeWidth = strokePx
                strokeColor = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOutlineVariant)
                setContentPadding(0, 0, 0, 0)
            }
            val inner = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            val className = group.riskClass?.let { activity.getString(RemoteDeviceWords.controllerClassLabel(it)) }
                ?: activity.getString(R.string.external_control_class_other)
            val header = CollapsibleSectionHeader(activity).apply {
                setTitle(activity.getString(R.string.external_control_group_title_count, className, group.verbs.size))
            }
            val flow = createResponsiveVerbFlow().apply {
                val pad = activity.resources.getDimensionPixelSize(R.dimen.margin_small) * DOUBLE_MARGIN
                setPadding(pad, pad, pad, pad)
            }
            group.verbs.forEach { verb -> flow.addView(buildVerbCard(target, verb), verbCardLayoutParams()) }

            val hasRun = group.verbs.any { runs[TargetVerbKey(target.device.deviceId, it.name)] != null }
            val openByDefault = ExternalControlUiPolicy.shouldExpandVerbGroupByDefault(group.riskClass, hasRun)
            header.setExpanded(openByDefault, notify = false)
            flow.isVisible = openByDefault
            header.setOnExpandedChangeListener { expanded ->
                if (!expanded && flow.hasFocus()) header.requestFocus()
                flow.isVisible = expanded
            }

            inner.addView(header)
            inner.addView(flow)
            groupCard.addView(inner)
            container.addView(
                groupCard,
                LinearLayout.LayoutParams(MATCH, WRAP).apply { bottomMargin = marginSmall * DOUBLE_MARGIN },
            )
        }
    }

    private fun createResponsiveVerbFlow(): ColumnFlowLayout = ColumnFlowLayout(activity).apply {
        attachResponsiveColumns(TWO_COLUMN_MIN_WIDTH_DP, TWO_COLUMNS)
    }

    private fun buildVerbCard(target: RemoteControlTarget, verb: RemoteTargetVerb): View {
        val values = valuesFor(TargetVerbKey(target.device.deviceId, verb.name))
        val row = RemoteTargetVerbRowView(activity, verb, values, target.device.product) { chosen, args ->
            confirmThenSend(target.device.deviceId, chosen, args)
        }
        verbRows[verb.name] = row
        return row.root
    }

    private fun verbCardLayoutParams(): LinearLayout.LayoutParams {
        val marginSmall = activity.resources.getDimensionPixelSize(R.dimen.margin_small)
        return LinearLayout.LayoutParams(MATCH, WRAP).apply { bottomMargin = marginSmall * DOUBLE_MARGIN }
    }

    private fun valuesFor(key: TargetVerbKey) = object : TargetVerbValues {
        override fun read(arg: String): String? = viewModel.typedValue(key, arg)

        override fun write(arg: String, value: String) = viewModel.type(key, arg, value)
    }

    private fun confirmThenSend(deviceId: String, verb: RemoteTargetVerb, args: JsonObject) {
        // The newest row of the device: its key or its entry may have changed since the verb row was built.
        val currentTarget = lastTargets.firstOrNull { it.device.deviceId == deviceId }
        val send = {
            lastTargets.firstOrNull { it.device.deviceId == deviceId }?.let { viewModel.send(it, verb, args) }
        }
        if (!verb.needsConfirm) {
            send()
            return
        }
        val action = RemoteCommandLogText.summary(activity, verb.name, verb.summary)
        val title = currentTarget?.device?.deviceName?.let { name ->
            activity.getString(
                R.string.external_control_send_title_named,
                action,
                BidiFormatter.getInstance().unicodeWrap(name),
            )
        } ?: activity.getString(R.string.external_control_send_title)
        val messageParts = buildList {
            verb.riskClass?.let { add(activity.getString(RemoteDeviceWords.controllerClassLabel(it))) }
            if (verb.returns == RemoteTargetVerb.RETURNS_AFTER_SIGN_IN) {
                add(activity.getString(R.string.external_control_restart_returns_after_sign_in))
            }
        }
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(title)
            .setNegativeButton(R.string.external_control_cancel, null)
            .setPositiveButton(R.string.external_control_send) { _, _ -> send() }
        if (messageParts.isNotEmpty()) dialog.setMessage(messageParts.joinToString("\n"))
        dialog.showBoundTo(activity)?.getButton(DialogInterface.BUTTON_NEGATIVE)?.requestFocus()
    }

    private fun revealCommands() {
        val header = sections.headerExternalControlTargetCommands
        val card = sections.externalControlTargetCommands
        header.setExpanded(true)
        OneShotPreDrawListener.add(binding.externalControlScroll) {
            val bounds = Rect()
            card.getDrawingRect(bounds)
            binding.externalControlScroll.offsetDescendantRectToMyCoords(card, bounds)
            binding.externalControlScroll.smoothScrollTo(0, bounds.top)
            header.requestFocus()
        }
        binding.externalControlScroll.invalidate()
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

    private fun LinearLayout.addSentLine(label: String, status: String?, divider: Boolean) {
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
                    RemoteCommandAnswer.STATUS_FAILED,
                    RemoteCommandAnswer.STATUS_REFUSED,
                    -> setTextColor(MaterialColors.getColor(this, androidx.appcompat.R.attr.colorError))
                }
            }
        )
    }

    private companion object {
        const val KEY_TARGETS = "external_control__c1"
        const val KEY_SENT = "external_control__c3"
        const val TARGET_TILE_MIN_WIDTH_DP = 160
        const val TARGET_TILE_MAX_COLUMNS = 3
        const val TWO_COLUMNS = 2
        const val TWO_COLUMN_MIN_WIDTH_DP = 520
        const val CARD_STROKE_DP = 1
        const val DOUBLE_MARGIN = 2
        const val MATCH = LinearLayout.LayoutParams.MATCH_PARENT
        const val WRAP = LinearLayout.LayoutParams.WRAP_CONTENT
    }
}
