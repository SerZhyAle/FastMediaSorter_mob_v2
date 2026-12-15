package com.sza.fastmediasorter.ui.remotecontrol.helpers

import android.content.Context
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import androidx.core.view.doOnDetach
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.color.MaterialColors
import com.google.android.material.slider.Slider
import com.google.gson.JsonObject
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.remotecontrol.RemoteCommandAnswer
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteSendOutcome
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTargetArg
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTargetVerb
import com.sza.fastmediasorter.ui.common.widget.CollapsibleSectionHeader
import com.sza.fastmediasorter.ui.remotecontrol.GroupRunKey
import com.sza.fastmediasorter.ui.remotecontrol.TargetVerbRun
import kotlin.math.roundToInt

internal interface ControlPanelValues {
    fun read(verbName: String, arg: String): String?
    fun write(verbName: String, arg: String, value: String)
}

internal interface ControlPanelListener {
    fun onSendVerb(verb: RemoteTargetVerb, args: JsonObject, groupId: ControlPanelGroupId)
}

internal data class ControlPanelRenderState(
    val deviceId: String,
    val targetProgramName: String,
    val targetProduct: String?,
    val verbs: List<RemoteTargetVerb>,
    val powerCountdownActive: Boolean,
    val groupRuns: Map<GroupRunKey, TargetVerbRun>,
    val listAnswers: Map<GroupRunKey, RemoteSendOutcome.Answered>,
    val initialVolumePercent: Int?,
    val initialMuted: Boolean?,
)

/**
 * One-press C2 command panel grouped by user intent (WINDOW.md 0.20 section 4 C2):
 * fixed intent groups, sliders for volume and brightness, 4 media buttons, inline `..` forms
 * with optional fields behind `More`, list row actions, per-group live answers, and
 * closed disabled `not-allowed-there` group.
 */
@Suppress("TooManyFunctions")
internal class ExternalControlCommandPanelView(
    private val context: Context,
    private val values: ControlPanelValues,
    private val listener: ControlPanelListener,
) {
    val root = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

    private val touchMinPx = context.resources.getDimensionPixelSize(R.dimen.touch_target_min_height)
    private val marginSmallPx = context.resources.getDimensionPixelSize(R.dimen.margin_small)
    private val marginMediumPx = context.resources.getDimensionPixelSize(R.dimen.margin_medium)
    private val strokePx = (STROKE_WIDTH_DP * context.resources.displayMetrics.density).toInt().coerceAtLeast(1)

    private val underContainers = LinkedHashMap<ControlPanelGroupId, LinearLayout>()
    private var lastRenderKey: PanelBuildKey? = null
    private var lastSpec: ControlPanelSpec? = null
    private var openFormVerb: String? = null
    private var openFormGroup: ControlPanelGroupId? = null
    private var showMoreFields = false
    private var volumeMuted = false
    private var volumePercent = DEFAULT_SLIDER_PERCENT
    private var brightnessPercent = DEFAULT_SLIDER_PERCENT

    private data class PanelBuildKey(
        val deviceId: String,
        val targetProgramName: String,
        val verbs: List<RemoteTargetVerb>,
        val powerCountdownActive: Boolean,
    )

    fun render(state: ControlPanelRenderState) {
        state.initialVolumePercent?.let { volumePercent = it }
        state.initialMuted?.let { volumeMuted = it }
        val key = PanelBuildKey(
            deviceId = state.deviceId,
            targetProgramName = state.targetProgramName,
            verbs = state.verbs,
            powerCountdownActive = state.powerCountdownActive,
        )
        if (key != lastRenderKey) {
            lastRenderKey = key
            openFormVerb = null
            openFormGroup = null
            showMoreFields = false
            rebuild(state)
        }
        bindUnderAreas(state)
    }

    private fun rebuild(state: ControlPanelRenderState) {
        root.removeAllViews()
        underContainers.clear()
        val spec = ExternalControlPanelCatalog.buildPanel(state.verbs, state.powerCountdownActive)
        lastSpec = spec
        spec.groups.forEachIndexed { index, group ->
            if (index > 0) root.addView(dividerView())
            root.addView(buildGroupSection(state, group))
        }
        if (spec.notAllowed.isNotEmpty()) {
            root.addView(buildNotAllowedCard(spec.notAllowed))
        }
    }

    private fun buildGroupSection(state: ControlPanelRenderState, group: ControlPanelGroupSpec): View {
        val section = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, marginSmallPx, 0, marginSmallPx)
        }
        val heading = TextView(context).apply {
            text = ExternalControlPanelCatalog.groupHeading(context, group.id, state.targetProgramName)
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleSmall)
            setTextColor(MaterialColors.getColor(this, androidx.appcompat.R.attr.colorPrimary))
            setContractElementId(ExternalControlElementIds.group(group.id))
        }
        section.addView(heading, LinearLayout.LayoutParams(MATCH, WRAP))

        val actionsRow = WrappingButtonRow(context, marginSmallPx)
        group.verbs.forEach { verb -> addVerbControls(actionsRow, verb, group.id, state) }
        section.addView(
            actionsRow,
            LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = marginSmallPx },
        )

        val under = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        underContainers[group.id] = under
        section.addView(
            under,
            LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = marginSmallPx },
        )
        return section
    }

    private fun addVerbControls(
        row: WrappingButtonRow,
        verb: RemoteTargetVerb,
        groupId: ControlPanelGroupId,
        state: ControlPanelRenderState,
    ) {
        when (verb.name) {
            "device media-control" -> addMediaControls(row, verb, groupId)
            "device volume-set" -> addVolumeControls(row, verb, groupId)
            "device brightness-set" -> addPercentSlider(
                row = row,
                label = context.getString(R.string.external_control_verb_brightness),
                elementId = ExternalControlElementIds.command(verb.name),
                initialValue = brightnessPercent,
                onCommit = { chosen ->
                    brightnessPercent = chosen
                    val args = JsonObject().apply { addProperty("level", chosen) }
                    listener.onSendVerb(verb, args, groupId)
                },
            )
            else -> row.addView(buildActionButton(verb, groupId, state))
        }
    }

    private fun addMediaControls(
        row: WrappingButtonRow,
        verb: RemoteTargetVerb,
        groupId: ControlPanelGroupId,
    ) {
        ExternalControlPanelCatalog.mediaActions(verb).forEach { action ->
            val label = context.getString(ExternalControlPanelCatalog.mediaActionLabelRes(action))
            val btn = outlinedButton(label).apply {
                setContractElementId(ExternalControlElementIds.commandValue(verb.name, action))
                setOnClickListener {
                    val args = JsonObject().apply { addProperty("action", action) }
                    listener.onSendVerb(verb, args, groupId)
                }
            }
            row.addView(btn, LinearLayout.LayoutParams(WRAP, WRAP))
        }
    }

    private fun addVolumeControls(
        row: WrappingButtonRow,
        verb: RemoteTargetVerb,
        groupId: ControlPanelGroupId,
    ) {
        addPercentSlider(
            row = row,
            label = context.getString(R.string.external_control_verb_volume),
            elementId = ExternalControlElementIds.command(verb.name),
            initialValue = volumePercent,
            onCommit = { chosen ->
                volumePercent = chosen
                val args = JsonObject().apply { addProperty("level", chosen) }
                listener.onSendVerb(verb, args, groupId)
            },
        )
        val muteBtn = outlinedButton(context.getString(R.string.external_control_verb_mute)).apply {
            setContractElementId(
                ExternalControlElementIds.commandValue(verb.name, ExternalControlElementIds.VALUE_MUTE),
            )
            setOnClickListener {
                volumeMuted = !volumeMuted
                val args = JsonObject().apply { addProperty("mute", volumeMuted) }
                listener.onSendVerb(verb, args, groupId)
            }
        }
        row.addView(muteBtn, LinearLayout.LayoutParams(WRAP, WRAP))
    }

    private fun addPercentSlider(
        row: WrappingButtonRow,
        label: String,
        elementId: String,
        initialValue: Int,
        onCommit: (Int) -> Unit,
    ) {
        val holder = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = touchMinPx
            // The Material slider reports itself invisible to a UI dump, so the line around it carries the id and the
            // word; the caption stops speaking for itself, or a screen reader would say the word twice.
            contentDescription = label
            setContractElementId(elementId)
        }
        val titleView = TextView(context).apply {
            text = label
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val valueView = TextView(context).apply {
            text = context.getString(R.string.external_control_percent_value, initialValue)
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
            setPadding(marginSmallPx, 0, 0, 0)
        }
        val slider = Slider(context).apply {
            valueFrom = 0f
            valueTo = PERCENT_MAX.toFloat()
            stepSize = 1f
            value = initialValue.coerceIn(0, PERCENT_MAX).toFloat()
            contentDescription = label
            val changeListener = Slider.OnChangeListener { _, newValue, fromUser ->
                val pct = newValue.roundToInt()
                valueView.text = context.getString(R.string.external_control_percent_value, pct)
                if (fromUser && !isDragging) {
                    onCommit(pct)
                }
            }
            val touchListener = object : Slider.OnSliderTouchListener {
                override fun onStartTrackingTouch(slider: Slider) {
                    isDragging = true
                }

                override fun onStopTrackingTouch(slider: Slider) {
                    isDragging = false
                    onCommit(slider.value.roundToInt())
                }
            }
            addOnChangeListener(changeListener)
            addOnSliderTouchListener(touchListener)
            doOnDetach {
                removeOnChangeListener(changeListener)
                removeOnSliderTouchListener(touchListener)
            }
        }
        holder.addView(titleView, LinearLayout.LayoutParams(WRAP, WRAP))
        holder.addView(
            slider,
            LinearLayout.LayoutParams(0, WRAP, 1f).apply { marginStart = marginSmallPx },
        )
        holder.addView(valueView, LinearLayout.LayoutParams(WRAP, WRAP))
        row.addView(holder, LinearLayout.LayoutParams(MATCH, WRAP))
    }

    private var isDragging = false

    private fun buildActionButton(
        verb: RemoteTargetVerb,
        groupId: ControlPanelGroupId,
        state: ControlPanelRenderState,
    ): MaterialButton {
        val caption = ExternalControlPanelCatalog.buttonCaption(context, verb)
        return outlinedButton(caption).apply {
            setContractElementId(ExternalControlElementIds.command(verb.name))
            setOnClickListener {
                if (ExternalControlPanelCatalog.usesInlineForm(verb)) {
                    toggleInlineForm(verb, groupId, state)
                } else {
                    listener.onSendVerb(verb, JsonObject(), groupId)
                }
            }
        }
    }

    private fun toggleInlineForm(
        verb: RemoteTargetVerb,
        groupId: ControlPanelGroupId,
        state: ControlPanelRenderState,
    ) {
        if (openFormVerb == verb.name && openFormGroup == groupId) {
            openFormVerb = null
            openFormGroup = null
        } else {
            openFormVerb = verb.name
            openFormGroup = groupId
            showMoreFields = false
        }
        bindUnderAreas(state)
    }

    private fun bindUnderAreas(state: ControlPanelRenderState) {
        val spec = lastSpec ?: return
        underContainers.forEach { (groupId, container) ->
            container.removeAllViews()
            val group = spec.groups.firstOrNull { it.id == groupId } ?: return@forEach
            if (openFormGroup == groupId) {
                val formVerb = group.verbs.firstOrNull { it.name == openFormVerb }
                if (formVerb != null) {
                    container.addView(buildInlineForm(formVerb, groupId, state))
                }
            }
            val key = GroupRunKey(state.deviceId, groupId)
            state.groupRuns[key]?.let { run -> addRunStatus(container, run, state.targetProduct) }
            state.listAnswers[key]?.let { listAnswer ->
                addListRows(container, group, listAnswer, spec, groupId)
            }
        }
    }

    private fun addRunStatus(
        container: LinearLayout,
        run: TargetVerbRun,
        targetProduct: String?,
    ) {
        val text = when {
            run.waiting -> RemoteDeviceWords.waiting(context, run.transport, run.driveWaitMinutes)
            else -> run.outcome?.let { RemoteTargetAnswerText.text(context, it, targetProduct) }
        } ?: return
        val statusView = TextView(context).apply {
            this.text = text
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
            setPadding(0, marginSmallPx / HALF_DIVISOR, 0, 0)
            val answered = run.outcome as? RemoteSendOutcome.Answered
            val isSuccess = answered != null && (
                answered.status == RemoteCommandAnswer.STATUS_DONE ||
                    answered.status == RemoteCommandAnswer.STATUS_ACCEPTED
                )
            val isError = run.outcome != null && !run.waiting && !isSuccess
            if (isError) {
                setTextColor(MaterialColors.getColor(this, androidx.appcompat.R.attr.colorError))
            }
            setContractElementId(
                if (run.waiting) {
                    ExternalControlElementIds.waiting(run.transport)
                } else {
                    ExternalControlElementIds.answer(run.verbName)
                },
            )
        }
        container.addView(statusView, LinearLayout.LayoutParams(MATCH, WRAP))
    }

    private fun addListRows(
        container: LinearLayout,
        group: ControlPanelGroupSpec,
        answer: RemoteSendOutcome.Answered,
        spec: ControlPanelSpec,
        groupId: ControlPanelGroupId,
    ) {
        val listVerb = group.verbs.firstOrNull { it.name in LIST_VERBS } ?: return
        val items = RemoteListAnswerParser.parseRows(listVerb.name, answer.data)
        if (items.isEmpty()) {
            container.addView(
                TextView(context).apply {
                    setText(R.string.external_control_list_empty)
                    setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
                },
            )
            return
        }
        val rowVerbs = rowActionVerbsFor(listVerb.name, spec)
        items.forEachIndexed { position, item ->
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, marginSmallPx / HALF_DIVISOR, 0, marginSmallPx / HALF_DIVISOR)
            }
            val labelView = TextView(context).apply {
                text = item.label
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
            }
            row.addView(labelView, LinearLayout.LayoutParams(0, WRAP, 1f).apply { marginEnd = marginSmallPx })
            if (item.actionTarget.isNotBlank()) {
                rowVerbs.forEach { actionVerb ->
                    val btn = outlinedButton(ExternalControlPanelCatalog.captionText(context, actionVerb)).apply {
                        setContractElementId(ExternalControlElementIds.commandRow(actionVerb.name, position))
                        setOnClickListener {
                            val args = RemoteListAnswerParser.buildRowActionArgs(actionVerb, item)
                            listener.onSendVerb(actionVerb, args, groupId)
                        }
                    }
                    row.addView(btn, LinearLayout.LayoutParams(WRAP, WRAP).apply { marginStart = marginSmallPx })
                }
            }
            container.addView(row, LinearLayout.LayoutParams(MATCH, WRAP))
        }
    }

    private fun rowActionVerbsFor(listVerbName: String, spec: ControlPanelSpec): List<RemoteTargetVerb> {
        val names = when (listVerbName) {
            "broadcast list" -> listOf("broadcast stop")
            "share list" -> listOf("share remove")
            "schedule list" -> listOf("schedule run", "schedule remove")
            else -> emptyList()
        }
        return names.mapNotNull { spec.allByName[it] }
            .filter { it.access != com.sza.fastmediasorter.domain.remotecontrol.RemoteAccessLevel.NO_ACCESS }
    }

    private fun buildInlineForm(
        verb: RemoteTargetVerb,
        groupId: ControlPanelGroupId,
        state: ControlPanelRenderState,
    ): View {
        val card = MaterialCardView(context).apply {
            radius = context.resources.getDimension(R.dimen.card_corner_radius)
            cardElevation = 0f
            strokeWidth = strokePx
            strokeColor = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOutlineVariant)
            setContentPadding(marginMediumPx, marginSmallPx, marginMediumPx, marginSmallPx)
        }
        val box = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val requiredArgs = verb.args.filter { it.required }
        val optionalArgs = verb.args.filterNot { it.required }
        val primaryArgs = if (requiredArgs.isNotEmpty()) requiredArgs else optionalArgs
        val hiddenOptional = if (requiredArgs.isNotEmpty()) optionalArgs else emptyList()

        lateinit var sendBtn: MaterialButton
        val refreshBtn = { sendBtn.isEnabled = collectArguments(verb) != null }

        primaryArgs.forEach { arg -> addArgInput(box, verb.name, arg, refreshBtn) }
        if (hiddenOptional.isNotEmpty()) {
            val optBox = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                isVisible = showMoreFields
            }
            hiddenOptional.forEach { arg -> addArgInput(optBox, verb.name, arg, refreshBtn) }
            val moreBtn = outlinedButton(context.getString(R.string.external_control_more)).apply {
                setContractElementId(ExternalControlElementIds.MORE)
                setOnClickListener {
                    showMoreFields = !showMoreFields
                    optBox.isVisible = showMoreFields
                }
            }
            box.addView(moreBtn, LinearLayout.LayoutParams(WRAP, WRAP).apply { topMargin = marginSmallPx })
            box.addView(optBox, LinearLayout.LayoutParams(MATCH, WRAP))
        }

        sendBtn = MaterialButton(context).apply {
            isAllCaps = false
            minimumHeight = touchMinPx
            setText(R.string.external_control_send)
            setContractElementId(ExternalControlElementIds.SEND)
            setOnClickListener {
                collectArguments(verb)?.let { args ->
                    openFormVerb = null
                    openFormGroup = null
                    listener.onSendVerb(verb, args, groupId)
                    bindUnderAreas(state)
                }
            }
        }
        refreshBtn()
        box.addView(sendBtn, LinearLayout.LayoutParams(WRAP, WRAP).apply { topMargin = marginSmallPx })
        card.addView(box)
        return card
    }

    private fun addArgInput(
        parent: LinearLayout,
        verbName: String,
        arg: RemoteTargetArg,
        onChanged: () -> Unit,
    ) {
        val label = ExternalControlPanelCatalog.fieldLabel(context, arg)
        when (arg.kind) {
            RemoteTargetArg.KIND_BOOL -> addCheckBoxInput(parent, verbName, arg, label, onChanged)
            RemoteTargetArg.KIND_ENUM -> addEnumInput(parent, verbName, arg, label, onChanged)
            else -> addTextInput(parent, verbName, arg, label, onChanged)
        }
    }

    private fun addCheckBoxInput(
        parent: LinearLayout,
        verbName: String,
        arg: RemoteTargetArg,
        label: String,
        onChanged: () -> Unit,
    ) {
        val box = MaterialCheckBox(context).apply {
            text = label
            setContractElementId(ExternalControlElementIds.argument(verbName, arg.name))
            minimumHeight = touchMinPx
            isChecked = (values.read(verbName, arg.name) ?: arg.default) == true.toString()
            setOnCheckedChangeListener { _, checked ->
                values.write(verbName, arg.name, checked.toString())
                onChanged()
            }
        }
        parent.addView(box)
    }

    private fun addEnumInput(
        parent: LinearLayout,
        verbName: String,
        arg: RemoteTargetArg,
        label: String,
        onChanged: () -> Unit,
    ) {
        val choices = if (arg.required) arg.values else listOf("") + arg.values
        val spinner = Spinner(context).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_item, choices).apply {
                setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
            minimumHeight = touchMinPx
            isFocusable = true
            contentDescription = label
            setContractElementId(ExternalControlElementIds.argument(verbName, arg.name))
        }
        val current = values.read(verbName, arg.name) ?: arg.default
        val start = choices.indexOf(current).coerceAtLeast(0)
        spinner.setSelection(start, false)
        choices.getOrNull(start)?.let { values.write(verbName, arg.name, it) }
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                values.write(verbName, arg.name, choices[pos])
                onChanged()
            }

            override fun onNothingSelected(p: AdapterView<*>?) = Unit
        }
        parent.addView(
            TextView(context).apply {
                text = label
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
            },
        )
        parent.addView(spinner)
    }

    private fun addTextInput(
        parent: LinearLayout,
        verbName: String,
        arg: RemoteTargetArg,
        label: String,
        onChanged: () -> Unit,
    ) {
        val field = EditText(context).apply {
            hint = label
            minimumHeight = touchMinPx
            setContractElementId(ExternalControlElementIds.argument(verbName, arg.name))
            inputType = if (arg.kind == RemoteTargetArg.KIND_INT) {
                InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED
            } else {
                InputType.TYPE_CLASS_TEXT
            }
            setText(values.read(verbName, arg.name) ?: arg.default.orEmpty())
            doAfterTextChanged {
                values.write(verbName, arg.name, it?.toString().orEmpty())
                onChanged()
            }
        }
        parent.addView(field, LinearLayout.LayoutParams(MATCH, WRAP))
    }

    private fun collectArguments(verb: RemoteTargetVerb): JsonObject? {
        val args = JsonObject()
        val ok = verb.args.all { arg ->
            val raw = (values.read(verb.name, arg.name) ?: arg.default).orEmpty()
            putArg(args, arg, raw)
        }
        return args.takeIf { ok }
    }

    private fun putArg(args: JsonObject, arg: RemoteTargetArg, value: String): Boolean {
        val number = value.trim().toLongOrNull()
        return when {
            arg.kind == RemoteTargetArg.KIND_BOOL -> {
                val checked = value == true.toString()
                if (checked || arg.required) args.addProperty(arg.name, checked)
                true
            }
            value.isBlank() -> !arg.required
            arg.kind != RemoteTargetArg.KIND_INT -> true.also { args.addProperty(arg.name, value) }
            number != null -> true.also { args.addProperty(arg.name, number) }
            else -> false
        }
    }

    private fun buildNotAllowedCard(denied: List<RemoteTargetVerb>): View {
        val card = MaterialCardView(context).apply {
            radius = context.resources.getDimension(R.dimen.card_corner_radius)
            cardElevation = 0f
            strokeWidth = strokePx
            strokeColor = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOutlineVariant)
            setContentPadding(0, 0, 0, 0)
        }
        val inner = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val header = CollapsibleSectionHeader(context).apply {
            setTitle(context.getString(R.string.external_control_not_allowed_there, denied.size))
            setHeadingElementId(ExternalControlElementIds.NOT_ALLOWED_THERE)
            setExpanded(false, notify = false)
        }
        val row = WrappingButtonRow(context, marginSmallPx).apply {
            setPadding(marginMediumPx, marginSmallPx, marginMediumPx, marginMediumPx)
            isVisible = false
        }
        denied.flatMap(::deniedButtons).forEach { btn ->
            btn.isEnabled = false
            row.addView(btn, LinearLayout.LayoutParams(WRAP, WRAP))
        }
        header.setOnExpandedChangeListener { expanded ->
            if (!expanded && row.hasFocus()) header.requestFocus()
            row.isVisible = expanded
        }
        inner.addView(header)
        inner.addView(row)
        card.addView(inner)
        return card
    }

    // A refused command shows the controls it would have had, so its words stay the ones of the open groups.
    private fun deniedButtons(verb: RemoteTargetVerb): List<MaterialButton> =
        if (verb.name == "device media-control") {
            ExternalControlPanelCatalog.mediaActions(verb).map { action ->
                outlinedButton(context.getString(ExternalControlPanelCatalog.mediaActionLabelRes(action))).apply {
                    setContractElementId(ExternalControlElementIds.commandValue(verb.name, action))
                }
            }
        } else {
            listOf(
                outlinedButton(ExternalControlPanelCatalog.buttonCaption(context, verb)).apply {
                    setContractElementId(ExternalControlElementIds.command(verb.name))
                },
            )
        }

    private fun outlinedButton(label: String): MaterialButton =
        MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            isAllCaps = false
            minimumHeight = touchMinPx
            text = label
            isFocusable = true
        }

    private fun dividerView(): View = View(context).apply {
        setBackgroundColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOutlineVariant))
        layoutParams = LinearLayout.LayoutParams(MATCH, DIVIDER_PX)
    }

    private companion object {
        const val STROKE_WIDTH_DP = 1
        const val DIVIDER_PX = 1
        const val HALF_DIVISOR = 2
        const val PERCENT_MAX = 100
        const val DEFAULT_SLIDER_PERCENT = 50
        const val MATCH = LinearLayout.LayoutParams.MATCH_PARENT
        const val WRAP = LinearLayout.LayoutParams.WRAP_CONTENT
        val LIST_VERBS = setOf("broadcast list", "share list", "schedule list")
    }
}
