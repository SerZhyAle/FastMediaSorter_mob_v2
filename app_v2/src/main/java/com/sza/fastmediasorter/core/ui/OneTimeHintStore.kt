package com.sza.fastmediasorter.core.ui

import android.content.Context
import com.sza.fastmediasorter.core.debug.StrictModeHelper

/**
 * Single source of truth for one-time screen hints that have already been shown or dismissed.
 *
 * The abstraction hides the backing storage so dismissal policies stay unit-testable on the JVM.
 */
interface OneTimeHintStore {

    fun isDismissed(hintId: String): Boolean

    fun markDismissed(hintId: String)

    /**
     * Marks [hintId] as consumed on its first show and returns true once; subsequent calls return false.
     */
    fun consumeFirstShow(hintId: String): Boolean

    companion object {
        const val NAMESPACE = "one_time_hints_state"
    }
}

/**
 * Default [OneTimeHintStore] backed by a dedicated SharedPreferences namespace.
 *
 * Disk access is wrapped in [StrictModeHelper] because screens evaluate hint visibility during view setup.
 */
class SharedPreferencesOneTimeHintStore(context: Context) : OneTimeHintStore {

    private val prefs = StrictModeHelper.allowDiskReads {
        context.applicationContext
            .getSharedPreferences(OneTimeHintStore.NAMESPACE, Context.MODE_PRIVATE)
    }

    override fun isDismissed(hintId: String): Boolean =
        StrictModeHelper.allowDiskReads { prefs.getBoolean(hintId, false) }

    override fun markDismissed(hintId: String) {
        StrictModeHelper.allowDiskWrites { prefs.edit().putBoolean(hintId, true).apply() }
    }

    override fun consumeFirstShow(hintId: String): Boolean {
        if (isDismissed(hintId)) return false
        markDismissed(hintId)
        return true
    }
}
