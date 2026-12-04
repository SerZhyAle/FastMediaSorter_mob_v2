package com.sza.fastmediasorter.ui.launcher.grid

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** S5193: which desktop densities shrink a cell's edit controls to the declared compact floor. */
class LauncherCompactEditTargetsTest {

    @Test
    fun `only the densities above standard take compact edit targets`() {
        assertFalse(LauncherGridGeometry.usesCompactEditTargets(0.75f))
        assertFalse(LauncherGridGeometry.usesCompactEditTargets(1f))
        assertTrue(LauncherGridGeometry.usesCompactEditTargets(1.25f))
        assertTrue(LauncherGridGeometry.usesCompactEditTargets(1.5f))
    }
}
