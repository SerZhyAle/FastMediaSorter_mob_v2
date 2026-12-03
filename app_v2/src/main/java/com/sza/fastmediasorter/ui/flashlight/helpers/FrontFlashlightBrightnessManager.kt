package com.sza.fastmediasorter.ui.flashlight.helpers

import android.view.KeyEvent

/**
 * Owns the single brightness step the front flashlight is on (strategic S2777 ADR-1). Every input the
 * screen offers - a tap on a step, a vertical swipe and a hardware key - moves this one index, so the
 * highlighted step can never disagree with the light actually on the window.
 *
 * The step values are window brightness, never the device setting (S1796 ADR-2), and they are not
 * persisted: the flashlight comes back at full brightness on every run.
 */
class FrontFlashlightBrightnessManager {

    var currentLevel: Int = LEVELS.lastIndex
        private set

    val levelCount: Int get() = LEVELS.size

    fun setLevel(level: Int) {
        currentLevel = level.coerceIn(0, LEVELS.lastIndex)
    }

    fun shiftLevels(steps: Int) {
        setLevel(currentLevel + steps)
    }

    /**
     * The keyboard input of the same index: digits 1-5 pick a step, plus and minus move by one. Returns
     * false for any other key, which stays with the screen.
     */
    fun applyKey(keyCode: Int): Boolean {
        var consumed = true
        when (keyCode) {
            in KeyEvent.KEYCODE_1..KeyEvent.KEYCODE_5 -> setLevel(keyCode - KeyEvent.KEYCODE_1)
            in KeyEvent.KEYCODE_NUMPAD_1..KeyEvent.KEYCODE_NUMPAD_5 -> setLevel(keyCode - KeyEvent.KEYCODE_NUMPAD_1)
            // An unshifted "plus" key on most layouts reports EQUALS.
            KeyEvent.KEYCODE_PLUS, KeyEvent.KEYCODE_EQUALS, KeyEvent.KEYCODE_NUMPAD_ADD -> shiftLevels(1)
            KeyEvent.KEYCODE_MINUS, KeyEvent.KEYCODE_NUMPAD_SUBTRACT -> shiftLevels(-1)
            else -> consumed = false
        }
        return consumed
    }

    fun currentBrightness(): Float = LEVELS[currentLevel]

    private companion object {
        /**
         * The ends repeat the range the swipe gesture already covered before the steps existed, so no
         * glow this screen could produce is lost. The dimmest step is deliberately not black: a dark
         * screen reads as a crash, not as the lowest setting of a lamp.
         */
        val LEVELS = floatArrayOf(0.05f, 0.25f, 0.5f, 0.75f, 1.0f)
    }
}
