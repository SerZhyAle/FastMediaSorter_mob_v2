package com.sza.fastmediasorter.ui.player.helpers

import android.content.Context
import android.os.Build
import android.widget.Toast
import androidx.core.content.edit
import com.sza.fastmediasorter.R

/**
 * MEDIA-VIEWER rule 8.4: a missing function is disclosed. Link annotations are readable from API 35
 * only, and below it a tap on a link does nothing, so the limit is said once per installation.
 */
internal object PdfLinkSupportNotice {
    private const val PREFS_NAME = "pdf_viewer_notices"
    private const val KEY_LINKS_NOTICE_SHOWN = "links_need_android_15_shown"
    private const val API_PDF_LINKS = 35

    fun showOnce(context: Context) {
        if (Build.VERSION.SDK_INT >= API_PDF_LINKS) return
        val preferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (preferences.getBoolean(KEY_LINKS_NOTICE_SHOWN, false)) return
        preferences.edit { putBoolean(KEY_LINKS_NOTICE_SHOWN, true) }
        Toast.makeText(context, R.string.pdf_links_need_android_15, Toast.LENGTH_LONG).show()
    }
}
