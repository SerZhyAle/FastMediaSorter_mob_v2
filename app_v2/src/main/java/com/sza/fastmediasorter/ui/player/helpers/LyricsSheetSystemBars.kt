package com.sza.fastmediasorter.ui.player.helpers

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat

/**
 * Keeps the lyrics sheet between the system bars and its status icons readable. The player draws
 * edge to edge with light icons for its dark surface; the sheet uses the theme background, which is
 * light in the day theme, so the icons follow the sheet while it is shown and return on hide.
 */
class LyricsSheetSystemBars {

    private var savedLightStatus: Boolean? = null
    private var savedLightNavigation: Boolean? = null

    fun onShown(sheet: View) {
        ViewCompat.setOnApplyWindowInsetsListener(sheet) { view, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(sheet)
        val activity = sheet.context.findActivity() ?: return
        val controller = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
        if (savedLightStatus == null) {
            savedLightStatus = controller.isAppearanceLightStatusBars
            savedLightNavigation = controller.isAppearanceLightNavigationBars
        }
        val lightSheet = !isNight(sheet.context)
        controller.isAppearanceLightStatusBars = lightSheet
        controller.isAppearanceLightNavigationBars = lightSheet
    }

    fun onHidden(sheet: View) {
        val activity = sheet.context.findActivity() ?: return
        val controller = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
        savedLightStatus?.let { controller.isAppearanceLightStatusBars = it }
        savedLightNavigation?.let { controller.isAppearanceLightNavigationBars = it }
        savedLightStatus = null
        savedLightNavigation = null
    }

    private fun isNight(context: Context): Boolean =
        context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
            Configuration.UI_MODE_NIGHT_YES

    private tailrec fun Context.findActivity(): Activity? = when (this) {
        is Activity -> this
        is ContextWrapper -> baseContext.findActivity()
        else -> null
    }
}
