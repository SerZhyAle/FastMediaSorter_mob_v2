package com.sza.fastmediasorter.ui.launcher

import android.widget.ListPopupWindow
import androidx.core.graphics.ColorUtils
import com.sza.fastmediasorter.domain.model.AppSettings
import com.sza.fastmediasorter.ui.common.widget.TextContour
import com.sza.fastmediasorter.ui.launcher.gadget.formatTranslatorLanguageName
import com.sza.fastmediasorter.ui.launcher.grid.LauncherCellViewBinder
import com.sza.fastmediasorter.ui.launcher.helpers.LauncherDesktopGeometryManager
import com.sza.fastmediasorter.ui.launcher.helpers.LauncherDesktopQuickMenu
import com.sza.fastmediasorter.ui.launcher.helpers.LauncherWallpaperManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Verifies pure helpers and worst-case WCAG contrast bounds for FMSAND-6146.
 */
@Suppress("FunctionNaming")
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LauncherDesktopReadabilityTest {

    @Test
    fun `light theme labels clear WCAG contrast over brightest and darkest wallpaper lines`() {
        val intensity = LauncherWallpaperManager.effectiveBackdropIntensity(
            rawIntensity = AppSettings.DEFAULT_LAUNCHER_WALLPAPER_INTENSITY,
            isLightTheme = true,
        )
        val darkestWave = blendOver(
            fg = hslToArgb(HUE_BLUE_DARK, WAVE_SATURATION, LIGHT_WAVE_LIGHTNESS),
            bg = COLOR_WHITE,
            alpha = intensity,
        )
        val brightestWave = blendOver(
            fg = hslToArgb(HUE_YELLOW_BRIGHT, WAVE_SATURATION, LIGHT_WAVE_LIGHTNESS),
            bg = COLOR_WHITE,
            alpha = intensity,
        )
        val primaryMin = min(contrast(COLOR_BLACK, darkestWave), contrast(COLOR_BLACK, brightestWave))
        val secondaryMin = min(
            contrast(LIGHT_SECONDARY_TEXT, darkestWave),
            contrast(LIGHT_SECONDARY_TEXT, brightestWave),
        )
        assertTrue("Light primary contrast was $primaryMin", primaryMin >= WCAG_AAA_NORMAL)
        assertTrue("Light secondary contrast was $secondaryMin", secondaryMin >= WCAG_AA_NORMAL)
    }

    @Test
    fun `dark theme labels clear WCAG contrast over brightest and darkest wallpaper lines`() {
        val intensity = LauncherWallpaperManager.effectiveBackdropIntensity(
            rawIntensity = AppSettings.DEFAULT_LAUNCHER_WALLPAPER_INTENSITY,
            isLightTheme = false,
        )
        val brightestWave = blendOver(
            fg = hslToArgb(HUE_YELLOW_BRIGHT, WAVE_SATURATION, DARK_WAVE_LIGHTNESS),
            bg = COLOR_BLACK,
            alpha = intensity,
        )
        val darkestWave = blendOver(
            fg = hslToArgb(HUE_BLUE_DARK, WAVE_SATURATION, DARK_WAVE_LIGHTNESS),
            bg = COLOR_BLACK,
            alpha = intensity,
        )
        val plateBright = blendOver(fg = DARK_SURFACE_PLATE, bg = brightestWave, alpha = LABEL_PLATE_ALPHA)
        val plateDark = blendOver(fg = DARK_SURFACE_PLATE, bg = darkestWave, alpha = LABEL_PLATE_ALPHA)
        val contourBright = blendOver(fg = COLOR_BLACK, bg = brightestWave, alpha = DARK_CONTOUR_ALPHA)
        val primaryOverPlate = min(contrast(COLOR_WHITE, plateBright), contrast(COLOR_WHITE, plateDark))
        val secondaryOverPlate = min(
            contrast(DARK_SECONDARY_TEXT, plateBright),
            contrast(DARK_SECONDARY_TEXT, plateDark),
        )
        val primaryOverContour = contrast(COLOR_WHITE, contourBright)
        assertTrue("Dark primary plate contrast was $primaryOverPlate", primaryOverPlate >= WCAG_AAA_NORMAL)
        assertTrue("Dark secondary plate contrast was $secondaryOverPlate", secondaryOverPlate >= WCAG_AA_NORMAL)
        assertTrue("Dark primary contour contrast was $primaryOverContour", primaryOverContour >= WCAG_AAA_NORMAL)
    }

    @Test
    fun `TextContour selects light halo for dark ink, dark stroke for light ink, and honors explicit color`() {
        assertEquals(
            LIGHT_HALO,
            TextContour.resolveStrokeColorFor(COLOR_BLACK, null, DARK_CONTOUR, LIGHT_HALO),
        )
        assertEquals(
            LIGHT_HALO,
            TextContour.resolveStrokeColorFor(LIGHT_SECONDARY_TEXT, null, DARK_CONTOUR, LIGHT_HALO),
        )
        assertEquals(
            DARK_CONTOUR,
            TextContour.resolveStrokeColorFor(COLOR_WHITE, null, DARK_CONTOUR, LIGHT_HALO),
        )
        assertEquals(
            DARK_CONTOUR,
            TextContour.resolveStrokeColorFor(DARK_SECONDARY_TEXT, null, DARK_CONTOUR, LIGHT_HALO),
        )
        assertEquals(
            EXPLICIT_COLOR,
            TextContour.resolveStrokeColorFor(COLOR_BLACK, EXPLICIT_COLOR, DARK_CONTOUR, LIGHT_HALO),
        )
    }

    @Test
    fun `resolveCaptionMaxLines clamps single-word captions to one line`() {
        assertEquals(1, LauncherCellViewBinder.resolveCaptionMaxLines("StreamsPlayer", 2))
        assertEquals(1, LauncherCellViewBinder.resolveCaptionMaxLines("Автосортировка", 2))
        assertEquals(2, LauncherCellViewBinder.resolveCaptionMaxLines("Фото и перевод", 2))
        assertEquals(2, LauncherCellViewBinder.resolveCaptionMaxLines("Специальные возможности", 2))
        assertEquals(1, LauncherCellViewBinder.resolveCaptionMaxLines("Фото и перевод", 1))
    }

    @Test
    fun `formatTranslatorLanguageName returns localized names instead of raw codes`() {
        assertEquals(
            "Автоопределение",
            formatTranslatorLanguageName("auto", "Автоопределение", Locale.forLanguageTag("ru")),
        )
        val russianName = formatTranslatorLanguageName("ru", "Автоопределение", Locale.forLanguageTag("ru"))
        assertTrue(
            "Expected Russian name, got $russianName",
            russianName.isNotBlank() && !russianName.equals("ru", ignoreCase = true),
        )
        val englishName = formatTranslatorLanguageName("en", "Auto-detect", Locale.ENGLISH)
        assertEquals("English", englishName)
    }

    @Test
    fun `snapScrollYToRow rounds to nearest whole row within scroll range`() {
        assertEquals(
            0,
            LauncherDesktopGeometryManager.snapScrollYToRow(scrollY = 30, cellSizePx = 100, maxScrollY = 500),
        )
        assertEquals(
            100,
            LauncherDesktopGeometryManager.snapScrollYToRow(scrollY = 70, cellSizePx = 100, maxScrollY = 500),
        )
        assertEquals(
            500,
            LauncherDesktopGeometryManager.snapScrollYToRow(scrollY = 580, cellSizePx = 100, maxScrollY = 500),
        )
        assertEquals(
            0,
            LauncherDesktopGeometryManager.snapScrollYToRow(scrollY = 120, cellSizePx = 0, maxScrollY = 500),
        )
        assertEquals(
            0,
            LauncherDesktopGeometryManager.snapScrollYToRow(scrollY = 120, cellSizePx = 100, maxScrollY = 0),
        )
    }

    @Test
    fun `computePopupPlacement opens above press near bottom and clamps horizontally inside safe bounds`() {
        val placement = LauncherDesktopQuickMenu.computePopupPlacement(
            pressWindowX = TABLET_PRESS_X,
            pressWindowY = TABLET_PRESS_Y,
            hostLeft = 0,
            hostBottom = TABLET_SAFE_BOTTOM,
            safeLeft = 0,
            safeTop = TABLET_SAFE_TOP,
            safeRight = TABLET_SAFE_RIGHT,
            safeBottom = TABLET_SAFE_BOTTOM,
            popupWidthPx = POPUP_WIDTH_PX,
            menuHeightPx = MENU_HEIGHT_PX,
        )
        val top = TABLET_SAFE_BOTTOM + placement.verticalOffsetPx
        val bottom = top + MENU_HEIGHT_PX
        val left = placement.horizontalOffsetPx
        val right = left + POPUP_WIDTH_PX
        assertTrue("Popup bottom $bottom exceeded safe bottom $TABLET_SAFE_BOTTOM", bottom <= TABLET_SAFE_BOTTOM)
        assertTrue("Popup should open above press y=$TABLET_PRESS_Y, top=$top", top < TABLET_PRESS_Y)
        assertTrue("Popup left $left escaped safe left", left >= 0)
        assertTrue("Popup right $right escaped safe right $TABLET_SAFE_RIGHT", right <= TABLET_SAFE_RIGHT)
        assertEquals(ListPopupWindow.WRAP_CONTENT, placement.maxHeightPx)
    }

    private fun contrast(fg: Int, bg: Int): Double {
        val l1 = ColorUtils.calculateLuminance(fg)
        val l2 = ColorUtils.calculateLuminance(bg)
        return (max(l1, l2) + CONTRAST_OFFSET) / (min(l1, l2) + CONTRAST_OFFSET)
    }

    private fun blendOver(fg: Int, bg: Int, alpha: Float): Int {
        val clamped = alpha.coerceIn(0f, 1f)
        val inv = 1f - clamped
        val r = (((fg shr RED_SHIFT) and BYTE_MASK) * clamped + ((bg shr RED_SHIFT) and BYTE_MASK) * inv).toInt()
        val g = (((fg shr GREEN_SHIFT) and BYTE_MASK) * clamped + ((bg shr GREEN_SHIFT) and BYTE_MASK) * inv).toInt()
        val b = ((fg and BYTE_MASK) * clamped + (bg and BYTE_MASK) * inv).toInt()
        return (ALPHA_MASK) or (r shl RED_SHIFT) or (g shl GREEN_SHIFT) or b
    }

    private fun hslToArgb(h: Float, s: Float, l: Float): Int {
        val c = (1f - abs(2f * l - 1f)) * s
        val x = c * (1f - abs((h / HUE_SECTOR_DEG) % 2f - 1f))
        val m = l - c / 2f
        val (r, g, b) = when {
            h < SECTOR_60 -> Triple(c + m, x + m, m)
            h < SECTOR_120 -> Triple(x + m, c + m, m)
            h < SECTOR_180 -> Triple(m, c + m, x + m)
            h < SECTOR_240 -> Triple(m, x + m, c + m)
            h < SECTOR_300 -> Triple(x + m, m, c + m)
            else -> Triple(c + m, m, x + m)
        }
        val ri = (r * CHANNEL_MAX).toInt().coerceIn(0, CHANNEL_MAX)
        val gi = (g * CHANNEL_MAX).toInt().coerceIn(0, CHANNEL_MAX)
        val bi = (b * CHANNEL_MAX).toInt().coerceIn(0, CHANNEL_MAX)
        return ALPHA_MASK or (ri shl RED_SHIFT) or (gi shl GREEN_SHIFT) or bi
    }

    private companion object {
        const val COLOR_BLACK = 0xFF000000.toInt()
        const val COLOR_WHITE = 0xFFFFFFFF.toInt()
        const val LIGHT_SECONDARY_TEXT = 0xFF49454F.toInt()
        const val DARK_SECONDARY_TEXT = 0xFFCAC4D0.toInt()
        const val DARK_SURFACE_PLATE = 0xFF1C1B1F.toInt()
        const val DARK_CONTOUR = 0xCC000000.toInt()
        const val LIGHT_HALO = 0xE6FFFFFF.toInt()
        const val EXPLICIT_COLOR = 0xFF123456.toInt()

        const val HUE_BLUE_DARK = 240f
        const val HUE_YELLOW_BRIGHT = 60f
        const val WAVE_SATURATION = 0.80f
        const val LIGHT_WAVE_LIGHTNESS = 0.35f
        const val DARK_WAVE_LIGHTNESS = 0.65f
        const val LABEL_PLATE_ALPHA = 0.82f
        const val DARK_CONTOUR_ALPHA = 0.80f

        const val WCAG_AA_NORMAL = 4.5
        const val WCAG_AAA_NORMAL = 7.0
        const val CONTRAST_OFFSET = 0.05

        const val TABLET_PRESS_X = 760
        const val TABLET_PRESS_Y = 1140
        const val TABLET_SAFE_TOP = 48
        const val TABLET_SAFE_RIGHT = 800
        const val TABLET_SAFE_BOTTOM = 1180
        const val POPUP_WIDTH_PX = 280
        const val MENU_HEIGHT_PX = 300

        const val ALPHA_MASK = 0xFF000000.toInt()
        const val BYTE_MASK = 0xFF
        const val RED_SHIFT = 16
        const val GREEN_SHIFT = 8
        const val CHANNEL_MAX = 255
        const val HUE_SECTOR_DEG = 60f
        const val SECTOR_60 = 60f
        const val SECTOR_120 = 120f
        const val SECTOR_180 = 180f
        const val SECTOR_240 = 240f
        const val SECTOR_300 = 300f
    }
}
