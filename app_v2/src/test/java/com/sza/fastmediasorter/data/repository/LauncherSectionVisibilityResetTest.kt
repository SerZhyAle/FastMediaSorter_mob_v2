package com.sza.fastmediasorter.data.repository

import android.content.Context
import com.sza.fastmediasorter.data.local.preferences.SharedPreferencesCollapsibleSectionStore
import com.sza.fastmediasorter.domain.model.launcher.LauncherOrientation
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * FMSAND-5678: the launcher reset unfolds every desktop section, and nothing else in the shared
 * collapsible-section namespace.
 *
 * Robolectric rather than plain JUnit: the clear is a prefix scan over the real preferences file, and a
 * prefix that also matched another screen's keys would reset that screen's folds without any visible
 * failure on the launcher.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LauncherSectionVisibilityResetTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Test
    fun `clearAll unfolds sections of both orientations and every screen`() {
        val repository = LauncherSectionVisibilityRepositoryImpl(context)
        repository.setExpanded(LauncherOrientation.PORTRAIT, FIRST_SCREEN, SECTION, expanded = false)
        repository.setExpanded(LauncherOrientation.LANDSCAPE, FIRST_SCREEN, SECTION, expanded = false)
        repository.setExpanded(LauncherOrientation.PORTRAIT, SECOND_SCREEN, SECTION, expanded = false)

        repository.clearAll()

        assertFalse(repository.isCollapsed(LauncherOrientation.PORTRAIT, FIRST_SCREEN, SECTION))
        assertFalse(repository.isCollapsed(LauncherOrientation.LANDSCAPE, FIRST_SCREEN, SECTION))
        assertFalse(repository.isCollapsed(LauncherOrientation.PORTRAIT, SECOND_SCREEN, SECTION))
    }

    @Test
    fun `clearAll keeps the fold state of other screens`() {
        val store = SharedPreferencesCollapsibleSectionStore(context)
        store.setExpanded(OTHER_SCREEN_KEY, false)

        LauncherSectionVisibilityRepositoryImpl(context).clearAll()

        assertFalse(store.isExpanded(OTHER_SCREEN_KEY, true))
    }

    @Test
    fun `clearAll on an empty store leaves it readable`() {
        val repository = LauncherSectionVisibilityRepositoryImpl(context)

        repository.clearAll()

        assertFalse(repository.isCollapsed(LauncherOrientation.PORTRAIT, FIRST_SCREEN, SECTION))
    }

    private companion object {
        const val FIRST_SCREEN = 0
        const val SECOND_SCREEN = 1

        /** The literal `LauncherCellCommand.SECTION_WIDGETS` seeds - the target duplicated across screens. */
        const val SECTION = "widgets"

        /** A settings-screen key in the same namespace, whose screen name starts with "launcher" too. */
        const val OTHER_SCREEN_KEY = "launcher_settings__section_taskbar"
    }
}
