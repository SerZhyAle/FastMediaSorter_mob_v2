package com.sza.fastmediasorter.ui.remotecontrol.helpers

import android.content.Context
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import androidx.core.view.isVisible
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.color.MaterialColors
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.notification.externalControlLabel
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.remotecontrol.RemoteConsentMode
import com.sza.fastmediasorter.domain.remotecontrol.RemoteControllerGrant
import com.sza.fastmediasorter.domain.remotecontrol.RemoteRiskClass
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbSpec
import com.sza.fastmediasorter.ui.common.widget.CollapsibleSectionHeader
import com.sza.fastmediasorter.ui.common.widget.ColumnFlowLayout
import com.sza.fastmediasorter.ui.common.widget.FocusMaterialCardView
import com.sza.fastmediasorter.ui.settings.helpers.RemoteCommandLogText

internal interface RemoteControllerChoiceListener {
    fun grant(deviceId: String, enabled: Boolean)
    fun choose(deviceId: String, risk: RemoteRiskClass, mode: RemoteConsentMode?)
}

/**
 * Compact controller device card for T3: puts the Allow toggle in the header trailing slot so collapsed
 * devices pack as single-line tiles while granted devices expand full-width with compact class rows.
 */
internal class RemoteControllerRowView(
    private val context: Context,
    private val deviceId: String,
    private val listener: RemoteControllerChoiceListener,
    private val onExpansionChanged: () -> Unit = {},
) {
    val root = FocusMaterialCardView(context).apply {
        radius = context.resources.getDimension(R.dimen.card_corner_radius)
        cardElevation = context.resources.getDimension(R.dimen.card_elevation_low)
        setContentPadding(0, 0, 0, 0)
        strokeWidth = (STROKE_WIDTH_DP * context.resources.displayMetrics.density).toInt().coerceAtLeast(1)
        strokeColor = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOutlineVariant)
    }

    private val body = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val header = CollapsibleSectionHeader(context)
    private val grantSwitch = MaterialCheckBox(context).apply {
        id = View.generateViewId()
        val touchMin = context.resources.getDimensionPixelSize(R.dimen.touch_target_min_height)
        minimumWidth = touchMin
        minimumHeight = touchMin
        isFocusable = true
        isClickable = true
    }
    private val classes = ColumnFlowLayout(context).apply {
        val pad = context.resources.getDimensionPixelSize(R.dimen.margin_medium)
        setPadding(pad, pad / HALF_DIVISOR, pad, pad)
        attachResponsiveColumns(TWO_COLUMN_MIN_WIDTH_DP, TWO_COLUMNS)
    }
    private val error = TextView(context).apply {
        setText(R.string.external_control_save_failed)
        setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
        setTextColor(MaterialColors.getColor(this, androidx.appcompat.R.attr.colorError))
        val pad = context.resources.getDimensionPixelSize(R.dimen.margin_medium)
        val padBottom = context.resources.getDimensionPixelSize(R.dimen.margin_small)
        setPadding(pad, 0, pad, padBottom)
        isVisible = false
    }

    private var foldedBeforeBind = false
    private var initialized = false
    private var boundCommands: List<RemoteVerbSpec>? = null
    private var lastDevice: SftpRendezvousDevice? = null
    private var lastGrant: RemoteControllerGrant? = null
    private var rows: Map<RemoteRiskClass, ExternalControlClassRow> = emptyMap()

    init {
        header.setTrailingControl(grantSwitch)
        header.setHeaderNextFocusRightId(grantSwitch.id)
        body.addView(header)
        body.addView(classes)
        body.addView(error)
        root.addView(body)

        grantSwitch.setOnClickListener {
            val requested = grantSwitch.isChecked
            grantSwitch.isChecked = !requested
            if (requested) header.setExpanded(true)
            listener.grant(deviceId, requested)
        }
        header.setOnExpandedChangeListener { expanded ->
            foldedBeforeBind = !expanded
            if (!expanded && classes.hasFocus()) header.requestFocus()
            classes.isVisible = expanded && grantSwitch.isChecked
            updateHeaderSummary()
            root.parent?.requestLayout()
            onExpansionChanged()
        }
    }

    fun isCardExpanded(): Boolean = header.isExpanded()

    fun setCardExpanded(expanded: Boolean) {
        header.setExpanded(expanded)
    }

    fun bind(
        device: SftpRendezvousDevice,
        grant: RemoteControllerGrant?,
        failed: Boolean,
        commands: List<RemoteVerbSpec>,
    ) {
        lastDevice = device
        lastGrant = grant
        if (commands != boundCommands) {
            boundCommands = commands
            classes.removeAllViews()
            rows = RemoteRiskClass.entries.mapNotNull { risk ->
                val verbs = commands.filter { it.riskClass == risk }
                if (verbs.isEmpty()) {
                    null
                } else {
                    risk to ExternalControlClassRow(context, risk, verbs) { mode ->
                        listener.choose(deviceId, risk, mode)
                    }.also { classes.addView(it.root) }
                }
            }.toMap()
        }
        header.setTitle(device.deviceName)
        val allowLabel = context.getString(R.string.external_control_allow_device)
        grantSwitch.contentDescription = "$allowLabel, ${device.deviceName}"
        grantSwitch.isChecked = grant != null
        val borderAttr = if (grant != null) {
            androidx.appcompat.R.attr.colorPrimary
        } else {
            com.google.android.material.R.attr.colorOutlineVariant
        }
        root.strokeColor = MaterialColors.getColor(root, borderAttr)

        if (!initialized) {
            // WINDOW.md T3: granted devices open expanded on entry; ungranted devices start collapsed.
            foldedBeforeBind = grant == null
            header.setExpanded(!foldedBeforeBind, notify = false)
            initialized = true
        }
        classes.isVisible = grant != null && !foldedBeforeBind
        rows.forEach { (risk, row) -> row.bind(grant?.modeFor(risk)) }
        error.isVisible = failed
        updateHeaderSummary()
    }

    private fun updateHeaderSummary() {
        val device = lastDevice ?: return
        val program = RemoteDeviceWords.program(context, device.product)
        val presence = RemoteDeviceWords.presence(context, device)
        val grant = lastGrant
        val totalClasses = rows.size
        val summary = if (grant != null && foldedBeforeBind && totalClasses > 0) {
            val enabledClasses = rows.keys.count { grant.modeFor(it) != null }
            context.getString(
                R.string.external_control_device_meta_granted,
                program,
                presence,
                enabledClasses,
                totalClasses,
            )
        } else {
            context.getString(R.string.external_control_device_meta, program, presence)
        }
        header.setSummary(summary)
    }

    private companion object {
        const val STROKE_WIDTH_DP = 1
        const val HALF_DIVISOR = 2
        const val TWO_COLUMNS = 2
        const val TWO_COLUMN_MIN_WIDTH_DP = 520
    }
}

private class ExternalControlClassRow(
    context: Context,
    risk: RemoteRiskClass,
    verbs: List<RemoteVerbSpec>,
    onChoice: (RemoteConsentMode?) -> Unit,
) {
    val root = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        val verticalPad = context.resources.getDimensionPixelSize(R.dimen.margin_small)
        setPadding(0, verticalPad, 0, verticalPad)
    }
    private val modes = listOf(null, RemoteConsentMode.ASK, RemoteConsentMode.ALWAYS)
    private val choices = Spinner(context)
    private var selected: RemoteConsentMode? = null

    init {
        val classLabel = context.getString(risk.externalControlLabel())
        val textColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        textColumn.addView(
            TextView(context).apply {
                text = classLabel
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleSmall)
            }
        )
        textColumn.addView(
            TextView(context).apply {
                text = verbs.joinToString(", ") { RemoteCommandLogText.summary(context, it.name, it.summary) }
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
                setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
        )
        val marginSmall = context.resources.getDimensionPixelSize(R.dimen.margin_small)
        root.addView(
            textColumn,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = marginSmall
            },
        )

        val labels = listOf(
            R.string.external_control_no_access,
            R.string.external_control_ask,
            R.string.external_control_always,
        ).map(context::getString)
        choices.adapter = ArrayAdapter(context, android.R.layout.simple_spinner_item, labels).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        choices.id = View.generateViewId()
        choices.minimumHeight = context.resources.getDimensionPixelSize(R.dimen.touch_target_min_height)
        choices.isFocusable = true
        choices.contentDescription = classLabel
        choices.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val mode = modes[position]
                if (mode == selected) return
                // The stored mode stays on screen until the saved state comes back, as the radio group did;
                // a cancelled "Always allow" confirmation therefore leaves nothing to undo.
                bind(selected)
                onChoice(mode)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        root.addView(
            choices,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT),
        )
    }

    fun bind(mode: RemoteConsentMode?) {
        selected = mode
        choices.setSelection(modes.indexOf(mode), false)
    }
}
