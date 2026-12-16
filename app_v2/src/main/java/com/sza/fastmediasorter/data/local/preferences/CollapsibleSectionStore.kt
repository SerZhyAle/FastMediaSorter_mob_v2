package com.sza.fastmediasorter.data.local.preferences

import android.content.Context
import com.sza.fastmediasorter.core.debug.StrictModeHelper

/**
 * Single source of truth for collapsible-section expanded state.
 *
 * Keys are caller-supplied `<screen>__<section>` strings
 * (see [com.sza.fastmediasorter.ui.common.widget.CollapsibleSectionsManager]).
 * The abstraction hides the storage medium so it can be swapped later without touching screens.
 */
interface CollapsibleSectionStore {

    fun isExpanded(key: String, default: Boolean): Boolean

    fun setExpanded(key: String, expanded: Boolean)

    /**
     * Drops the stored state of every key starting with [prefix], so each of those sections reads its
     * caller's default again. The namespace is shared by every screen, which is why the clear is scoped
     * by prefix and never wipes the whole file.
     */
    fun clearKeysWithPrefix(prefix: String)

    companion object {
        /** One consolidated SharedPreferences namespace replacing the legacy per-screen files. */
        const val NAMESPACE = "collapsible_sections_state"
    }
}

/**
 * Default [CollapsibleSectionStore] backed by one consolidated SharedPreferences namespace.
 *
 * Disk access is wrapped in [StrictModeHelper] to mirror the existing settings orchestrators,
 * since expanded state is read synchronously while a screen is being created.
 */
class SharedPreferencesCollapsibleSectionStore(context: Context) : CollapsibleSectionStore {

    private val prefs = StrictModeHelper.allowDiskReads {
        context.applicationContext
            .getSharedPreferences(CollapsibleSectionStore.NAMESPACE, Context.MODE_PRIVATE)
    }

    override fun isExpanded(key: String, default: Boolean): Boolean =
        StrictModeHelper.allowDiskReads { prefs.getBoolean(key, default) }

    override fun setExpanded(key: String, expanded: Boolean) {
        StrictModeHelper.allowDiskWrites { prefs.edit().putBoolean(key, expanded).apply() }
    }

    override fun clearKeysWithPrefix(prefix: String) {
        val stale = StrictModeHelper.allowDiskReads { prefs.all.keys.filter { it.startsWith(prefix) } }
        if (stale.isEmpty()) return
        StrictModeHelper.allowDiskWrites {
            val editor = prefs.edit()
            stale.forEach { editor.remove(it) }
            editor.apply()
        }
    }
}
