package com.sza.fastmediasorter.ui.remotecontrol.helpers

import android.content.Context
import android.text.InputType
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.button.MaterialButton
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.gson.JsonObject
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTargetArg
import com.sza.fastmediasorter.domain.remotecontrol.controller.RemoteTargetVerb
import com.sza.fastmediasorter.ui.remotecontrol.TargetVerbRun

/** Where a verb row reads and keeps what the person typed, so a rebuilt row shows it again. */
internal interface TargetVerbValues {
    fun read(arg: String): String?
    fun write(arg: String, value: String)
}

/** One remote verb of the chosen device (WINDOW.md C2): its summary, a field per argument, `Send` and the answer. */
internal class RemoteTargetVerbRowView(
    private val context: Context,
    private val verb: RemoteTargetVerb,
    private val values: TargetVerbValues,
    onSend: (RemoteTargetVerb, JsonObject) -> Unit,
) {
    val root = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val button = MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle)
    private val answer = TextView(context).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
    private var waiting = false

    init {
        root.addView(
            TextView(context).apply {
                text = verb.summary
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleSmall)
            }
        )
        verb.args.forEach(::addField)
        button.setText(R.string.external_control_send)
        button.contentDescription = "${context.getString(R.string.external_control_send)}, ${verb.summary}"
        button.isFocusable = true
        button.setOnClickListener { arguments()?.let { onSend(verb, it) } }
        root.addView(button, LinearLayout.LayoutParams(WRAP, WRAP))
        root.addView(answer)
        refreshButton()
    }

    fun bind(run: TargetVerbRun?) {
        waiting = run?.waiting == true
        val text = when {
            run != null && waiting -> RemoteDeviceWords.waiting(context, run.transport, run.driveWaitMinutes)
            else -> run?.outcome?.let { RemoteTargetAnswerText.text(context, it) }
        }
        answer.isVisible = text != null
        answer.text = text.orEmpty()
        refreshButton()
    }

    private fun refreshButton() {
        button.isEnabled = !waiting && arguments() != null
    }

    private fun addField(arg: RemoteTargetArg) {
        val label = listOf(arg.name, arg.description).filter(String::isNotBlank).joinToString(", ")
        when (arg.kind) {
            RemoteTargetArg.KIND_BOOL -> addCheckBox(arg, label)
            RemoteTargetArg.KIND_ENUM -> addChoice(arg, label)
            else -> addText(arg, label)
        }
    }

    private fun addCheckBox(arg: RemoteTargetArg, label: String) {
        val box = MaterialCheckBox(context)
        box.text = label
        box.isChecked = held(arg) == true.toString()
        box.setOnCheckedChangeListener { _, checked -> keep(arg, checked.toString()) }
        root.addView(box)
    }

    private fun addChoice(arg: RemoteTargetArg, label: String) {
        // An optional choice may stay empty, which leaves the argument out of the request.
        val choices = if (arg.required) arg.values else listOf("") + arg.values
        val spinner = Spinner(context)
        spinner.adapter = ArrayAdapter(context, android.R.layout.simple_spinner_item, choices).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        spinner.isFocusable = true
        spinner.contentDescription = label
        val start = choices.indexOf(held(arg)).coerceAtLeast(0)
        spinner.setSelection(start, false)
        choices.getOrNull(start)?.let { values.write(arg.name, it) }
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                keep(arg, choices[position])
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        root.addView(TextView(context).apply { text = label })
        root.addView(spinner)
    }

    private fun addText(arg: RemoteTargetArg, label: String) {
        val field = EditText(context)
        field.hint = label
        field.inputType = if (arg.kind == RemoteTargetArg.KIND_INT) {
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED
        } else {
            InputType.TYPE_CLASS_TEXT
        }
        field.setText(held(arg).orEmpty())
        field.doAfterTextChanged { keep(arg, it?.toString().orEmpty()) }
        root.addView(field, LinearLayout.LayoutParams(MATCH, WRAP))
    }

    private fun held(arg: RemoteTargetArg): String? = values.read(arg.name) ?: arg.default

    private fun keep(arg: RemoteTargetArg, value: String) {
        values.write(arg.name, value)
        refreshButton()
    }

    /** The request's `args`; null while a required one is missing or a number is not one. */
    private fun arguments(): JsonObject? {
        val args = JsonObject()
        return args.takeIf { verb.args.all { arg -> put(args, arg, held(arg).orEmpty()) } }
    }

    private fun put(args: JsonObject, arg: RemoteTargetArg, value: String): Boolean {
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

    private companion object {
        const val MATCH = LinearLayout.LayoutParams.MATCH_PARENT
        const val WRAP = LinearLayout.LayoutParams.WRAP_CONTENT
    }
}
