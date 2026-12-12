package com.sza.fastmediasorter.ui.settings

import android.os.Build
import com.sza.fastmediasorter.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * S3365: the scheduled deep-link branch left [SettingsActivity.resolveInitialTabPosition] - stale
 * EXTRA_OPEN_SCHEDULED intents are redirected to the program screen in onCreate before any tab
 * resolution, so only the plain precedence rules remain to cover here.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsActivityStateTest {

    @Test
    fun resolveInitialTabPosition_prefersExplicitTabOverSavedTab() {
        val position = SettingsActivity.resolveInitialTabPosition(
            adapterItemCount = 4,
            lastTabPosition = 2,
            initialTab = 1,
        )

        assertEquals(1, position)
    }

    @Test
    fun resolveInitialTabPosition_fallsBackToLastSavedTab() {
        val position = SettingsActivity.resolveInitialTabPosition(
            adapterItemCount = 4,
            lastTabPosition = 2,
            initialTab = -1,
        )

        assertEquals(2, position)
    }

    @Test
    fun resolveInitialTabPosition_defaultsToFirstTabWithNoHistory() {
        val position = SettingsActivity.resolveInitialTabPosition(
            adapterItemCount = 4,
            lastTabPosition = -1,
            initialTab = -1,
        )

        assertEquals(0, position)
    }

    @Test
    fun resolveTopInset_prefersLargerOfStatusBarAndCutout() {
        assertEquals(128, SettingsActivity.resolveTopInset(statusBarTop = 84, systemAndCutoutTop = 128))
        assertEquals(96, SettingsActivity.resolveTopInset(statusBarTop = 96, systemAndCutoutTop = 72))
    }

    @Test
    fun resolveBottomInset_usesImeInsetOnApi30AndAbove() {
        val bottom = SettingsActivity.resolveBottomInset(
            sdkInt = Build.VERSION_CODES.VANILLA_ICE_CREAM,
            navBarBottom = 64,
            systemAndCutoutBottom = 64,
            imeBottom = 860,
        )

        assertEquals(860, bottom)
    }

    @Test
    fun resolveBottomInset_fallsBackToNavAndCutoutWhenImeHidden() {
        val bottom = SettingsActivity.resolveBottomInset(
            sdkInt = Build.VERSION_CODES.VANILLA_ICE_CREAM,
            navBarBottom = 64,
            systemAndCutoutBottom = 80,
            imeBottom = 0,
        )

        assertEquals(80, bottom)
    }

    @Test
    fun resolveBottomInset_ignoresImeBelowApi30() {
        val bottom = SettingsActivity.resolveBottomInset(
            sdkInt = Build.VERSION_CODES.Q,
            navBarBottom = 48,
            systemAndCutoutBottom = 48,
            imeBottom = 860,
        )

        assertEquals(48, bottom)
    }

    @Test
    fun opensDirectlyFromSearch_forMyDevicesAndExternalControlOnly() {
        assertTrue(SettingsActivity.opensDirectlyFromSearch(R.id.row_my_devices))
        assertTrue(SettingsActivity.opensDirectlyFromSearch(R.id.btnOpenExternalControl))
        assertFalse(SettingsActivity.opensDirectlyFromSearch(R.id.row_saved_authorizations))
    }
}
