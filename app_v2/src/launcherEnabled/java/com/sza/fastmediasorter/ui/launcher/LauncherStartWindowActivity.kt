package com.sza.fastmediasorter.ui.launcher

import android.content.Intent
import com.sza.fastmediasorter.ui.main.MainActivity
import dagger.hilt.android.AndroidEntryPoint

/** App-only desktop entry with no HOME filter or home-task semantics. */
@AndroidEntryPoint
class LauncherStartWindowActivity : LauncherHomeActivity() {
    override val isHomeSurface: Boolean get() = false

    override fun leaveDesktop() {
        // All apps can open this window over a main window the task already holds; that one comes forward.
        startActivity(
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        )
        finish()
    }
}
