package com.sza.fastmediasorter.ui.remotecontrol.helpers

import android.content.Context
import android.text.TextUtils
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import androidx.core.view.isVisible
import com.google.android.material.checkbox.MaterialCheckBox
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.notification.externalControlLabel
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.remotecontrol.RemoteConsentMode
import com.sza.fastmediasorter.domain.remotecontrol.RemoteControllerGrant
import com.sza.fastmediasorter.domain.remotecontrol.RemoteRiskClass
import com.sza.fastmediasorter.domain.remotecontrol.RemoteVerbSpec
import com.sza.fastmediasorter.ui.common.widget.CollapsibleSectionHeader
import com.sza.fastmediasorter.ui.settings.helpers.RemoteCommandLogText

internal interface RemoteControllerChoiceListener {
    fun grant(deviceId: String, enabled: Boolean)
    fun choose(deviceId: String, risk: RemoteRiskClass, mode: RemoteConsentMode?)
}

internal class RemoteControllerRowView(
    private val context: Context,
    private val deviceId: String,
    commands: List<RemoteVerbSpec>,
    listener: RemoteControllerChoiceListener,
) {
    val root = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val header = CollapsibleSectionHeader(context)
    private val grantSwitch = MaterialCheckBox(context)
    private val classes = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val error = TextView(context).apply { setText(R.string.external_control_save_failed) }
    private var foldedBeforeBind = false
    private var initialized = false
    private val rows = RemoteRiskClass.entries.mapNotNull { risk ->
        val verbs = commands.filter { it.riskClass == risk }
        if (verbs.isEmpty()) {
            null
        } else {
            risk to ExternalControlClassRow(context, risk, verbs) { mode ->
                listener.choose(deviceId, risk, mode)
            }
        }
    }.toMap()

    init {
        root.addView(header)
        root.addView(grantSwitch)
        root.addView(classes)
        root.addView(error)
        grantSwitch.setText(R.string.external_control_allow_device)
        grantSwitch.setOnClickListener {
            val requested = grantSwitch.isChecked
            grantSwitch.isChecked = !requested
            if (requested) header.setExpanded(true)
            listener.grant(deviceId, requested)
        }
        rows.values.forEach { classes.addView(it.root) }
        header.setOnExpandedChangeListener {
            foldedBeforeBind = !it
            classes.isVisible = it && grantSwitch.isChecked
        }
    }

    fun bind(device: SftpRendezvousDevice, grant: RemoteControllerGrant?, failed: Boolean) {
        header.setTitle(
            context.getString(
                R.string.external_control_device_label,
                device.deviceName,
                RemoteDeviceWords.program(context, device.product),
                RemoteDeviceWords.presence(context, device),
            )
        )
        val allowLabel = context.getString(R.string.external_control_allow_device)
        grantSwitch.contentDescription = "$allowLabel, ${device.deviceName}"
        grantSwitch.isChecked = grant != null
        if (!initialized) {
            foldedBeforeBind = grant == null
            header.setExpanded(!foldedBeforeBind, notify = false)
            initialized = true
        }
        classes.isVisible = grant != null && !foldedBeforeBind
        rows.forEach { (risk, row) -> row.bind(grant?.modeFor(risk)) }
        error.isVisible = failed
    }
}

private class ExternalControlClassRow(
    context: Context,
    risk: RemoteRiskClass,
    verbs: List<RemoteVerbSpec>,
    onChoice: (RemoteConsentMode?) -> Unit,
) {
    val root = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val modes = listOf(null, RemoteConsentMode.ASK, RemoteConsentMode.ALWAYS)
    private val choices = Spinner(context)
    private var selected: RemoteConsentMode? = null

    init {
        val classLabel = context.getString(risk.externalControlLabel())
        root.addView(
            TextView(context).apply {
                text = classLabel
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleSmall)
            }
        )
        root.addView(
            TextView(context).apply {
                text = verbs.joinToString(", ") { RemoteCommandLogText.summary(context, it.name, it.summary) }
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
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
        root.addView(choices)
    }

    fun bind(mode: RemoteConsentMode?) {
        selected = mode
        choices.setSelection(modes.indexOf(mode), false)
    }
}
