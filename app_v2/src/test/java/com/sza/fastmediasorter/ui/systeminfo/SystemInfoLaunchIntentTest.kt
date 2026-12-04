package com.sza.fastmediasorter.ui.systeminfo

import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.sza.fastmediasorter.core.panel.AppLaunchPanelRouteIntents
import com.sza.fastmediasorter.core.panel.InternalRouteCatalog
import com.sza.fastmediasorter.core.panel.ProgramScreenGuardCatalog
import com.sza.fastmediasorter.ui.feedback.FeedbackActivity
import com.sza.fastmediasorter.ui.settings.SettingsActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Verifies SystemInfoActivity launch intent flags, guard bypass from Settings, and redirect target. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
@Suppress("FunctionNaming")
class SystemInfoLaunchIntentTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun `default intent remains guarded by KEY_SYSTEM_INFO`() {
        val intent = SystemInfoActivity.createIntent(context)
        assertFalse(intent.getBooleanExtra(SystemInfoActivity.EXTRA_OPENED_FROM_SETTINGS, false))
        assertEquals(
            InternalRouteCatalog.KEY_SYSTEM_INFO,
            ProgramScreenGuardCatalog.screenRouteKeyFor(SystemInfoActivity::class.java, intent),
        )
    }

    @Test
    fun `settings intent bypasses program guard`() {
        val intent = SystemInfoActivity.createIntent(context, openedFromSettings = true)
        assertTrue(intent.getBooleanExtra(SystemInfoActivity.EXTRA_OPENED_FROM_SETTINGS, false))
        assertNull(ProgramScreenGuardCatalog.screenRouteKeyFor(SystemInfoActivity::class.java, intent))
    }

    @Test
    fun `panel route intent remains guarded by KEY_SYSTEM_INFO`() {
        val intent = AppLaunchPanelRouteIntents.systemInfo(context)
        assertEquals(
            InternalRouteCatalog.KEY_SYSTEM_INFO,
            ProgramScreenGuardCatalog.screenRouteKeyFor(SystemInfoActivity::class.java, intent),
        )
    }

    @Test
    fun `settings redirect intent opens Operations tab with Additional programs expanded`() {
        val intent = AppLaunchPanelRouteIntents.systemInfoSettings(context)
        assertEquals(
            SettingsActivity.TAB_OPERATIONS,
            intent.getIntExtra(SettingsActivity.EXTRA_INITIAL_TAB, -1),
        )
        assertEquals(
            SettingsActivity.SECTION_ADDITIONAL_PROGRAMS,
            intent.getStringExtra(SettingsActivity.EXTRA_EXPAND_SECTION),
        )
    }

    @Test
    fun `settings extra does not bypass other guarded screens`() {
        val intent = Intent(context, FeedbackActivity::class.java).apply {
            putExtra(SystemInfoActivity.EXTRA_OPENED_FROM_SETTINGS, true)
        }
        assertEquals(
            InternalRouteCatalog.KEY_FEEDBACK,
            ProgramScreenGuardCatalog.screenRouteKeyFor(FeedbackActivity::class.java, intent),
        )
    }
}
