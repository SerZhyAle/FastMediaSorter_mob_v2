package com.sza.fastmediasorter.wear.ui.apps.waterflashlight

import android.view.KeyEvent
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * S3394 / S4930: the acceptance of the fix is a swim, so the timing and origin rules that separate
 * the owner's exit from a water-born key press, back swipe or screen-off are proven here instead
 * of on a wrist.
 */
class WaterFlashlightExitGateTest {

    private val gate = WaterFlashlightExitGate()

    @Test
    fun `short press does not leave`() {
        gate.onKeyDown(KEY, 1_000L)

        assertFalse(gate.onKeyUp(KEY, 1_000L + WaterFlashlightExitGate.EXIT_HOLD_MS - 1))
    }

    @Test
    fun `held press leaves`() {
        gate.onKeyDown(KEY, 1_000L)

        assertTrue(gate.onKeyUp(KEY, 1_000L + WaterFlashlightExitGate.EXIT_HOLD_MS))
    }

    @Test
    fun `release of another key is not the press being held`() {
        gate.onKeyDown(KEY, 1_000L)

        assertFalse(gate.onKeyUp(OTHER_KEY, 1_000L + WaterFlashlightExitGate.EXIT_HOLD_MS))
    }

    @Test
    fun `repeated downs of a short hold do not make it a long one`() {
        gate.onKeyDown(KEY, 1_000L)
        gate.onKeyDown(KEY, 1_100L)
        gate.onKeyDown(KEY, 1_200L)

        assertFalse(gate.onKeyUp(KEY, 1_000L + WaterFlashlightExitGate.EXIT_HOLD_MS - 1))
    }

    @Test
    fun `repeated downs of a held key do not restart the hold`() {
        gate.onKeyDown(KEY, 1_000L)
        gate.onKeyDown(KEY, 1_000L + WaterFlashlightExitGate.EXIT_HOLD_MS)

        assertTrue(gate.onKeyUp(KEY, 1_000L + WaterFlashlightExitGate.EXIT_HOLD_MS))
    }

    @Test
    fun `a held press does not carry over to the next press`() {
        gate.onKeyDown(KEY, 1_000L)
        assertTrue(gate.onKeyUp(KEY, 1_000L + WaterFlashlightExitGate.EXIT_HOLD_MS))

        gate.onKeyDown(KEY, 5_000L)

        assertFalse(gate.onKeyUp(KEY, 5_100L))
    }

    @Test
    fun `single orphan release does not leave`() {
        assertFalse(gate.onKeyUp(KEY, 1_000L))
    }

    @Test
    fun `three orphan releases inside the window leave`() {
        assertFalse(gate.onKeyUp(KEY, 1_000L))
        assertFalse(gate.onKeyUp(KEY, 1_200L))

        assertTrue(gate.onKeyUp(KEY, 1_400L))
    }

    @Test
    fun `orphan releases spread past the window do not leave`() {
        val step = WaterFlashlightExitGate.STREAK_WINDOW_MS + 1

        assertFalse(gate.onKeyUp(KEY, 1_000L))
        assertFalse(gate.onKeyUp(KEY, 1_000L + step))
        assertFalse(gate.onKeyUp(KEY, 1_000L + step * 2))
    }

    @Test
    fun `single back does not leave`() {
        assertFalse(gate.onBack(1_000L))
    }

    @Test
    fun `three backs inside the window leave`() {
        assertFalse(gate.onBack(1_000L))
        assertFalse(gate.onBack(1_300L))

        assertTrue(gate.onBack(1_600L))
    }

    @Test
    fun `backs spread past the window do not leave`() {
        val step = WaterFlashlightExitGate.STREAK_WINDOW_MS + 1

        assertFalse(gate.onBack(1_000L))
        assertFalse(gate.onBack(1_000L + step))
        assertFalse(gate.onBack(1_000L + step * 2))
    }

    @Test
    fun `a back after a completed streak starts a new one`() {
        gate.onBack(1_000L)
        gate.onBack(1_100L)
        assertTrue(gate.onBack(1_200L))

        assertFalse(gate.onBack(1_300L))
    }

    @Test
    fun `a matched short press breaks the back streak`() {
        gate.onBack(1_000L)
        gate.onBack(1_100L)
        gate.onKeyDown(KEY, 1_200L)
        assertFalse(gate.onKeyUp(KEY, 1_250L))

        assertFalse(gate.onBack(1_300L))
    }

    @Test
    fun `a key from a physical device is identified hardware`() {
        assertTrue(WaterFlashlightExitGate.isIdentifiedHardwareKey(deviceIsVirtual = false, flags = 0))
    }

    @Test
    fun `a key without a device is not identified hardware`() {
        assertFalse(WaterFlashlightExitGate.isIdentifiedHardwareKey(deviceIsVirtual = null, flags = 0))
    }

    @Test
    fun `a key from the virtual keyboard is not identified hardware`() {
        assertFalse(WaterFlashlightExitGate.isIdentifiedHardwareKey(deviceIsVirtual = true, flags = 0))
    }

    @Test
    fun `a key drawn on the glass is not identified hardware`() {
        assertFalse(
            WaterFlashlightExitGate.isIdentifiedHardwareKey(
                deviceIsVirtual = false,
                flags = KeyEvent.FLAG_VIRTUAL_HARD_KEY,
            ),
        )
    }

    @Test
    fun `an interactive non-configuration activity stop is a system-button leave`() {
        assertTrue(
            WaterFlashlightExitGate.isSystemButtonLeave(
                isInteractive = true,
                isChangingConfigurations = false,
            ),
        )
    }

    @Test
    fun `a non-interactive stop from palm cover or screen-off does not leave`() {
        assertFalse(
            WaterFlashlightExitGate.isSystemButtonLeave(
                isInteractive = false,
                isChangingConfigurations = false,
            ),
        )
    }

    @Test
    fun `a configuration-change stop does not leave`() {
        assertFalse(
            WaterFlashlightExitGate.isSystemButtonLeave(
                isInteractive = true,
                isChangingConfigurations = true,
            ),
        )
    }

    private companion object {
        const val KEY = 4L
        const val OTHER_KEY = 264L
    }
}
