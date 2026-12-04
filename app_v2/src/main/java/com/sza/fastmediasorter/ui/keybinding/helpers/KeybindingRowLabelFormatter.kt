package com.sza.fastmediasorter.ui.keybinding.helpers

import android.content.Context
import android.view.KeyEvent
import android.view.MotionEvent
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.input.InputTrigger
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject

/**
 * Translates [InputTrigger] instances to human-readable strings.
 * Also resolves command label keys from resource names.
 *
 * All display strings use [resources.getString] - never hardcoded.
 */
class KeybindingRowLabelFormatter @Inject constructor(
    @ApplicationContext private val context: Context
) {

    fun format(trigger: InputTrigger): String = when (trigger) {
        is InputTrigger.Key -> formatKey(trigger)
        is InputTrigger.GamepadButton -> formatGamepadButton(trigger.button)
        is InputTrigger.MouseButton -> formatMouseButton(trigger.button)
        is InputTrigger.GamepadAxis -> formatAxis(trigger)
        is InputTrigger.VrEvent -> formatVrEvent(trigger.xrEventType)
    }

    /** Resolves a command label from the string resource name convention. Falls back to raw commandId. */
    fun resolveCommandLabel(commandId: String): String {
        val resName = "keybinding_label_" + commandId.replace(".", "_")
        val id = context.resources.getIdentifier(resName, "string", context.packageName)
        return if (id != 0) context.getString(id) else commandId
    }

    /** Resolves a group header label from the string resource name convention. */
    fun resolveGroupLabel(resName: String): String {
        val id = context.resources.getIdentifier(resName, "string", context.packageName)
        return if (id != 0) context.getString(id) else resName
    }

    /** Localised label for an input-device slot key (matches the device strings produced by deviceOf). */
    fun deviceLabel(device: String): String = when (device) {
        "keyboard" -> context.getString(R.string.keybinding_device_keyboard)
        "gamepad" -> context.getString(R.string.keybinding_device_gamepad)
        "mouse" -> context.getString(R.string.keybinding_device_mouse)
        "vr" -> context.getString(R.string.keybinding_device_vr)
        else -> device
    }

    /**
     * Formats all device groups for a keybinding row ("<prefix> <triggers> | ...").
     * Avoids duplicating a textual device prefix (e.g. "VR" before "VR 0" or "VR Recenter").
     */
    fun formatRowBindings(bindings: Map<String, List<InputTrigger>>): String {
        val nonEmpty = bindings.filterValues { it.isNotEmpty() }
        if (nonEmpty.isEmpty()) return context.getString(R.string.keybinding_row_no_binding)
        return nonEmpty.entries.joinToString(" | ") { (device, triggers) ->
            val devicePrefix = when (device) {
                "keyboard" -> "⌨"
                "gamepad" -> "🎮"
                "mouse" -> "🖱"
                "vr" -> deviceLabel("vr")
                else -> device
            }
            formatPrefixedTriggers(devicePrefix, triggers)
        }
    }

    /**
     * Formats one device slot entry for the remap popup menu ("<Device>: <triggers or unset>").
     * Strips a redundant leading VR label prefix so VR entries read "VR: 0" instead of "VR: VR 0".
     */
    fun formatDeviceSummary(device: String, triggers: List<InputTrigger>?): String {
        val label = deviceLabel(device)
        val current = if (triggers.isNullOrEmpty()) {
            context.getString(R.string.keybinding_device_unset)
        } else if (device == "vr") {
            triggers.joinToString(", ") { stripLeadingPrefix(format(it), label) }
        } else {
            triggers.joinToString(", ") { format(it) }
        }
        return "$label: $current"
    }

    // ----- private formatters -----

    private fun formatPrefixedTriggers(prefix: String, triggers: List<InputTrigger>): String =
        if (triggers.size == 1) {
            val single = format(triggers.first())
            if (hasLeadingPrefix(single, prefix)) single else "$prefix $single"
        } else {
            val labels = triggers.joinToString(", ") { stripLeadingPrefix(format(it), prefix) }
            "$prefix $labels"
        }

    private fun hasLeadingPrefix(label: String, prefix: String): Boolean =
        label.startsWith("$prefix ", ignoreCase = true) ||
            label.startsWith("$prefix-", ignoreCase = true)

    private fun stripLeadingPrefix(label: String, prefix: String): String =
        if (hasLeadingPrefix(label, prefix)) {
            label.substring(prefix.length + 1)
        } else {
            label
        }

    private fun formatKey(trigger: InputTrigger.Key): String {
        val modParts = buildList {
            if (trigger.modifiers and KeyEvent.META_CTRL_ON != 0) add(context.getString(R.string.keybinding_input_mod_ctrl))
            if (trigger.modifiers and KeyEvent.META_SHIFT_ON != 0) add(context.getString(R.string.keybinding_input_mod_shift))
            if (trigger.modifiers and KeyEvent.META_ALT_ON != 0) add(context.getString(R.string.keybinding_input_mod_alt))
        }
        val keyLabel = keyLabel(trigger.keyCode)
        return if (modParts.isEmpty()) keyLabel else modParts.joinToString("+") + "+$keyLabel"
    }

    private fun keyLabel(keyCode: Int): String {
        val raw = KeyEvent.keyCodeToString(keyCode)
        return if (raw.startsWith("KEYCODE_")) {
            raw.removePrefix("KEYCODE_").replace("_", " ")
        } else {
            context.getString(R.string.keycode_unknown_label, keyCode)
        }
    }

    private fun formatGamepadButton(button: Int): String = when (button) {
        KeyEvent.KEYCODE_BUTTON_A -> context.getString(R.string.keybinding_input_gamepad_a)
        KeyEvent.KEYCODE_BUTTON_B -> context.getString(R.string.keybinding_input_gamepad_b)
        KeyEvent.KEYCODE_BUTTON_X -> context.getString(R.string.keybinding_input_gamepad_x)
        KeyEvent.KEYCODE_BUTTON_Y -> context.getString(R.string.keybinding_input_gamepad_y)
        KeyEvent.KEYCODE_BUTTON_L1 -> context.getString(R.string.keybinding_input_gamepad_l1)
        KeyEvent.KEYCODE_BUTTON_R1 -> context.getString(R.string.keybinding_input_gamepad_r1)
        KeyEvent.KEYCODE_BUTTON_L2 -> context.getString(R.string.keybinding_input_gamepad_l2)
        KeyEvent.KEYCODE_BUTTON_R2 -> context.getString(R.string.keybinding_input_gamepad_r2)
        KeyEvent.KEYCODE_BUTTON_THUMBL -> context.getString(R.string.keybinding_input_gamepad_thumbl)
        KeyEvent.KEYCODE_BUTTON_THUMBR -> context.getString(R.string.keybinding_input_gamepad_thumbr)
        KeyEvent.KEYCODE_BUTTON_START -> context.getString(R.string.keybinding_input_gamepad_start)
        KeyEvent.KEYCODE_BUTTON_SELECT -> context.getString(R.string.keybinding_input_gamepad_select)
        KeyEvent.KEYCODE_BUTTON_MODE -> context.getString(R.string.keybinding_input_gamepad_mode)
        KeyEvent.KEYCODE_DPAD_UP -> context.getString(R.string.keybinding_input_gamepad_dpad_up)
        KeyEvent.KEYCODE_DPAD_DOWN -> context.getString(R.string.keybinding_input_gamepad_dpad_down)
        KeyEvent.KEYCODE_DPAD_LEFT -> context.getString(R.string.keybinding_input_gamepad_dpad_left)
        KeyEvent.KEYCODE_DPAD_RIGHT -> context.getString(R.string.keybinding_input_gamepad_dpad_right)
        else -> context.getString(R.string.keybinding_fmt_gamepad_unknown, button)
    }

    private fun formatMouseButton(button: Int): String = when (button) {
        MotionEvent.BUTTON_PRIMARY -> context.getString(R.string.keybinding_input_mouse_left)
        MotionEvent.BUTTON_SECONDARY -> context.getString(R.string.keybinding_input_mouse_right)
        MotionEvent.BUTTON_TERTIARY -> context.getString(R.string.keybinding_input_mouse_middle)
        MotionEvent.BUTTON_BACK -> context.getString(R.string.keybinding_input_mouse_back)
        MotionEvent.BUTTON_FORWARD -> context.getString(R.string.keybinding_input_mouse_forward)
        else -> context.getString(R.string.keybinding_fmt_mouse_unknown, button)
    }

    private fun formatAxis(trigger: InputTrigger.GamepadAxis): String {
        val axisName = when (trigger.axis) {
            MotionEvent.AXIS_X -> context.getString(R.string.keybinding_input_axis_left_x)
            MotionEvent.AXIS_Y -> context.getString(R.string.keybinding_input_axis_left_y)
            MotionEvent.AXIS_Z -> context.getString(R.string.keybinding_input_axis_right_x)
            MotionEvent.AXIS_RZ -> context.getString(R.string.keybinding_input_axis_right_y)
            MotionEvent.AXIS_HAT_X -> context.getString(R.string.keybinding_input_axis_hat_x)
            MotionEvent.AXIS_HAT_Y -> context.getString(R.string.keybinding_input_axis_hat_y)
            MotionEvent.AXIS_LTRIGGER -> context.getString(R.string.keybinding_input_axis_ltrigger)
            MotionEvent.AXIS_RTRIGGER -> context.getString(R.string.keybinding_input_axis_rtrigger)
            else -> "Axis[${trigger.axis}]"
        }
        val dir = if (trigger.direction > 0) "+" else "–"
        return "$axisName$dir (>${trigger.threshold})"
    }

    // S1134: explicit map from the raw XrInputEventType code (as seeded in default_bindings.json) to a
    // human label. Codes that name a genuine VR input gesture reuse the existing command-label strings;
    // every other code has no real VR-input identity (no XrInputEventType taxonomy exists in the codebase),
    // so it falls back to a localized generic "VR %d" - never the raw "VR[$type]". Replaces a reflective
    // getIdentifier lookup that hid the missing-resource bug from lint and was an R8 shrinker risk; this
    // mirrors the explicit formatGamepadButton/formatMouseButton siblings above.
    private fun formatVrEvent(type: Int): String = when (type) {
        VR_EVENT_RECENTER -> context.getString(R.string.keybinding_label_vr_recenter)
        VR_EVENT_CONTROLLER_RAY -> context.getString(R.string.keybinding_label_vr_controller_ray)
        VR_EVENT_SWIPE_LEFT -> context.getString(R.string.keybinding_label_vr_swipe_left)
        VR_EVENT_SWIPE_RIGHT -> context.getString(R.string.keybinding_label_vr_swipe_right)
        VR_EVENT_SWIPE_UP -> context.getString(R.string.keybinding_label_vr_swipe_up)
        VR_EVENT_SWIPE_DOWN -> context.getString(R.string.keybinding_label_vr_swipe_down)
        VR_EVENT_DOUBLE_PINCH -> context.getString(R.string.keybinding_label_vr_double_pinch)
        else -> context.getString(R.string.keybinding_fmt_vr_unknown, type)
    }

    private companion object {
        // Raw XrInputEventType codes seeded in assets/input/default_bindings.json for the VR gesture
        // commands. Only genuine input gestures are named; action-only codes stay on the generic label.
        const val VR_EVENT_RECENTER = 10
        const val VR_EVENT_CONTROLLER_RAY = 17
        const val VR_EVENT_SWIPE_LEFT = 19
        const val VR_EVENT_SWIPE_RIGHT = 20
        const val VR_EVENT_SWIPE_UP = 21
        const val VR_EVENT_SWIPE_DOWN = 22
        const val VR_EVENT_DOUBLE_PINCH = 23
    }
}
