package com.sza.fastmediasorter.ui.launcher.menu

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.util.TypedValue
import android.view.ContextThemeWrapper
import androidx.annotation.AttrRes
import androidx.annotation.ColorInt
import androidx.annotation.StyleRes
import androidx.core.content.ContextCompat
import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.core.icon.PlateContrast
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Guards the launcher Start menu surface opacity and WCAG text contrast across light, dark, and
 * custom accent overlay themes.
 */
@Suppress("FunctionNaming") // backtick test names, project convention
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LauncherStartMenuContrastTest {

    @Test
    @Config(qualifiers = "notnight")
    fun `light theme top panel is opaque and meets contrast floor on surface and bottom sheet`() {
        val context = themedContext(R.style.Theme_FastMediaSorter_Launcher_TopPanel)
        assertTopPanelOpaqueAndMatched(context)
        assertRowGroupsContrast(context, "light")
    }

    @Test
    @Config(qualifiers = "night")
    fun `dark theme top panel is opaque and meets contrast floor on surface and bottom sheet`() {
        val context = themedContext(R.style.Theme_FastMediaSorter_Launcher_TopPanel)
        assertTopPanelOpaqueAndMatched(context)
        val surface = resolveThemeColor(context, com.google.android.material.R.attr.colorSurface)
        assertNotEquals("Dark theme surface must not resolve to white", Color.WHITE, surface)
        assertRowGroupsContrast(context, "dark")
    }

    @Test
    @Config(qualifiers = "notnight")
    fun `light custom accent overlays meet contrast floor for all Start menu row groups`() {
        val overlays = listOf(
            "LightGreen" to R.style.ThemeOverlay_FastMediaSorter_LightGreen,
            "LightBlue" to R.style.ThemeOverlay_FastMediaSorter_LightBlue,
            "LightRed" to R.style.ThemeOverlay_FastMediaSorter_LightRed,
        )
        for ((name, overlayRes) in overlays) {
            val context = themedContext(R.style.Theme_FastMediaSorter, overlayRes)
            assertRowGroupsContrast(context, name)
        }
    }

    @Test
    @Config(qualifiers = "night")
    fun `dark custom accent overlays meet contrast floor for all Start menu row groups`() {
        val overlays = listOf(
            "DarkGreen" to R.style.ThemeOverlay_FastMediaSorter_DarkGreen,
            "DarkBlue" to R.style.ThemeOverlay_FastMediaSorter_DarkBlue,
            "DarkRed" to R.style.ThemeOverlay_FastMediaSorter_DarkRed,
        )
        for ((name, overlayRes) in overlays) {
            val context = themedContext(R.style.Theme_FastMediaSorter, overlayRes)
            assertRowGroupsContrast(context, name)
        }
    }

    private fun themedContext(@StyleRes themeRes: Int, @StyleRes overlayRes: Int? = null): Context {
        val wrapped = ContextThemeWrapper(RuntimeEnvironment.getApplication(), themeRes)
        if (overlayRes != null) {
            wrapped.theme.applyStyle(overlayRes, true)
        }
        return wrapped
    }

    private fun assertTopPanelOpaqueAndMatched(context: Context) {
        val attrs = intArrayOf(android.R.attr.windowIsTranslucent, android.R.attr.windowBackground)
        val typedArray = context.obtainStyledAttributes(attrs)
        try {
            val isTranslucent = typedArray.getBoolean(ATTR_INDEX_TRANSLUCENT, false)
            assertFalse("TopPanel must stay opaque so Android 11 cannot blend onto black", isTranslucent)
            val background = typedArray.getDrawable(ATTR_INDEX_WINDOW_BG)
            assertTrue(
                "TopPanel windowBackground must be a ColorDrawable",
                background is ColorDrawable,
            )
            val colorDrawable = background as ColorDrawable
            assertEquals("TopPanel windowBackground must be fully opaque", OPAQUE_ALPHA, colorDrawable.alpha)
            val surface = resolveThemeColor(context, com.google.android.material.R.attr.colorSurface)
            assertEquals(
                "TopPanel windowBackground RGB must match colorSurface",
                surface and RGB_MASK,
                colorDrawable.color and RGB_MASK,
            )
        } finally {
            typedArray.recycle()
        }
    }

    private fun assertRowGroupsContrast(context: Context, themeName: String) {
        val surface = resolveThemeColor(context, com.google.android.material.R.attr.colorSurface)
        val sheetBg = resolveThemeColor(context, com.google.android.material.R.attr.colorSurfaceContainerLow)
        for ((index, attrRes) in ROW_GROUP_ATTRS.withIndex()) {
            val fg = resolveThemeColor(context, attrRes)
            val groupLabel = "group${index + 1}"
            val surfaceRatio = PlateContrast.contrastRatio(fg, surface)
            assertTrue(
                "$themeName $groupLabel on colorSurface ratio=$surfaceRatio (< $MIN_TEXT_CONTRAST)",
                surfaceRatio >= MIN_TEXT_CONTRAST,
            )
            val sheetRatio = PlateContrast.contrastRatio(fg, sheetBg)
            assertTrue(
                "$themeName $groupLabel on colorSurfaceContainerLow ratio=$sheetRatio (< $MIN_TEXT_CONTRAST)",
                sheetRatio >= MIN_TEXT_CONTRAST,
            )
        }
    }

    @ColorInt
    private fun resolveThemeColor(context: Context, @AttrRes attrRes: Int): Int {
        val typedValue = TypedValue()
        val resolved = context.theme.resolveAttribute(attrRes, typedValue, true)
        assertTrue("Theme attribute $attrRes failed to resolve", resolved)
        return if (typedValue.resourceId != 0) {
            ContextCompat.getColor(context, typedValue.resourceId)
        } else {
            typedValue.data
        }
    }

    private companion object {
        const val MIN_TEXT_CONTRAST = 4.5
        const val OPAQUE_ALPHA = 255
        const val RGB_MASK = 0x00FFFFFF
        const val ATTR_INDEX_TRANSLUCENT = 0
        const val ATTR_INDEX_WINDOW_BG = 1

        val ROW_GROUP_ATTRS = intArrayOf(
            R.attr.launcherStartRowGroup1,
            R.attr.launcherStartRowGroup2,
            R.attr.launcherStartRowGroup3,
            R.attr.launcherStartRowGroup4,
        )
    }
}
