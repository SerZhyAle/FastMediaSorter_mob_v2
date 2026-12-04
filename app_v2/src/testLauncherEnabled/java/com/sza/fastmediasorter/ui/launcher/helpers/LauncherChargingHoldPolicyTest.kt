package com.sza.fastmediasorter.ui.launcher.helpers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** S5000: what the charging-hold switch changes, pinned without a device. */
class LauncherChargingHoldPolicyTest {

    @Test
    fun `screen is held only when the switch is on and power is connected`() {
        assertTrue(LauncherChargingHoldPolicy.holdsScreen(keepOnWhileCharging = true, charging = true))
        assertFalse(LauncherChargingHoldPolicy.holdsScreen(keepOnWhileCharging = true, charging = false))
        assertFalse(LauncherChargingHoldPolicy.holdsScreen(keepOnWhileCharging = false, charging = true))
        assertFalse(LauncherChargingHoldPolicy.holdsScreen(keepOnWhileCharging = false, charging = false))
    }

    @Test
    fun `switch on silences the on-charge countdown whatever value is stored`() {
        assertEquals(0, LauncherChargingHoldPolicy.effectiveOnChargeTimeoutSeconds(120, keepOnWhileCharging = true))
    }

    @Test
    fun `switch off leaves the stored on-charge countdown untouched`() {
        assertEquals(120, LauncherChargingHoldPolicy.effectiveOnChargeTimeoutSeconds(120, keepOnWhileCharging = false))
        assertEquals(0, LauncherChargingHoldPolicy.effectiveOnChargeTimeoutSeconds(0, keepOnWhileCharging = false))
    }
}
