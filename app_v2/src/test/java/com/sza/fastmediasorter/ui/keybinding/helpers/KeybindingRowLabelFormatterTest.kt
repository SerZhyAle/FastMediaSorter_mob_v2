package com.sza.fastmediasorter.ui.keybinding.helpers

import android.view.KeyEvent
import com.sza.fastmediasorter.domain.input.InputTrigger
import com.sza.fastmediasorter.testing.ShadowKeyEventLabels
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * S1134: covers the VR trigger-label mapping. Uses a real Robolectric application context so the string
 * resources resolve for real - a named gesture code returns its gesture label, and every other code
 * returns the clean generic "VR %d", never the old raw "VR[type]" fallback that the screen used to show.
 */
// Robolectric 4.16.1 maxSdkVersion=34; targetSdkVersion=35 needs an explicit SDK pin. The shadow gives a key its
// platform name, which the keyboard part of a row shows.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [ShadowKeyEventLabels::class])
class KeybindingRowLabelFormatterTest {

    private val formatter = KeybindingRowLabelFormatter(RuntimeEnvironment.getApplication())

    @Test
    fun `genuine VR gesture codes map to their gesture labels`() {
        assertEquals("VR Recenter", formatter.format(InputTrigger.VrEvent(10)))
        assertEquals("Controller Ray", formatter.format(InputTrigger.VrEvent(17)))
        assertEquals("Swipe Left", formatter.format(InputTrigger.VrEvent(19)))
        assertEquals("Swipe Right", formatter.format(InputTrigger.VrEvent(20)))
        assertEquals("Swipe Up", formatter.format(InputTrigger.VrEvent(21)))
        assertEquals("Swipe Down", formatter.format(InputTrigger.VrEvent(22)))
        assertEquals("Double Pinch", formatter.format(InputTrigger.VrEvent(23)))
    }

    @Test
    fun `codes without a gesture identity fall back to the clean generic label`() {
        assertEquals("VR 0", formatter.format(InputTrigger.VrEvent(0)))
        assertEquals("VR 5", formatter.format(InputTrigger.VrEvent(5)))
        assertEquals("VR 15", formatter.format(InputTrigger.VrEvent(15)))
    }

    @Test
    fun `generic fallback never emits the old raw bracket form`() {
        val label = formatter.format(InputTrigger.VrEvent(99))

        assertEquals("VR 99", label)
        assertFalse(label.contains("["))
    }

    @Test
    fun `formatRowBindings avoids duplicating VR prefix for generic and VR-prefixed labels`() {
        assertEquals("VR 0", formatter.formatRowBindings(mapOf("vr" to listOf(InputTrigger.VrEvent(0)))))
        assertEquals("VR Recenter", formatter.formatRowBindings(mapOf("vr" to listOf(InputTrigger.VrEvent(10)))))
    }

    @Test
    fun `formatRowBindings prepends VR once for gesture labels without a VR prefix`() {
        assertEquals("VR Controller Ray", formatter.formatRowBindings(mapOf("vr" to listOf(InputTrigger.VrEvent(17)))))
        assertEquals("VR Swipe Left", formatter.formatRowBindings(mapOf("vr" to listOf(InputTrigger.VrEvent(19)))))
    }

    @Test
    fun `formatRowBindings joins multiple VR triggers under a single VR prefix`() {
        val bindings = mapOf("vr" to listOf(InputTrigger.VrEvent(0), InputTrigger.VrEvent(5)))
        assertEquals("VR 0, 5", formatter.formatRowBindings(bindings))
    }

    @Test
    fun `formatRowBindings formats mixed devices and empty map cleanly`() {
        val mixed = linkedMapOf<String, List<InputTrigger>>(
            "keyboard" to listOf(InputTrigger.Key(KeyEvent.KEYCODE_SPACE, 0)),
            "gamepad" to listOf(InputTrigger.GamepadButton(KeyEvent.KEYCODE_BUTTON_A)),
            "vr" to listOf(InputTrigger.VrEvent(0)),
        )
        assertEquals("⌨ Space | 🎮 A | VR 0", formatter.formatRowBindings(mixed))
        assertEquals("-", formatter.formatRowBindings(emptyMap()))
    }

    @Test
    fun `keys are named for people instead of by their platform constant`() {
        assertEquals("End", formatter.format(InputTrigger.Key(KeyEvent.KEYCODE_MOVE_END)))
        assertEquals("→", formatter.format(InputTrigger.Key(KeyEvent.KEYCODE_DPAD_RIGHT)))
        assertEquals("Rewind", formatter.format(InputTrigger.Key(KeyEvent.KEYCODE_MEDIA_REWIND)))
        assertEquals("Y", formatter.format(InputTrigger.Key(KeyEvent.KEYCODE_Y)))
        assertEquals("Volume Up", formatter.format(InputTrigger.Key(KeyEvent.KEYCODE_VOLUME_UP)))
    }

    @Test
    fun `formatDeviceSummary strips redundant VR prefix in remap popup`() {
        assertEquals("VR: 0", formatter.formatDeviceSummary("vr", listOf(InputTrigger.VrEvent(0))))
        assertEquals("VR: Recenter", formatter.formatDeviceSummary("vr", listOf(InputTrigger.VrEvent(10))))
        assertEquals("VR: Controller Ray", formatter.formatDeviceSummary("vr", listOf(InputTrigger.VrEvent(17))))
        assertEquals("Keyboard: (not set)", formatter.formatDeviceSummary("keyboard", null))
    }
}
