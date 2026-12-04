package com.sza.fastmediasorter.wear.data.preferences

import android.content.Context
import com.sza.fastmediasorter.wear.domain.repository.WearSectionExpansionRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

private const val PREFS_NAME = "wear_section_expansion"

/**
 * [WearSectionExpansionRepository] in a small preferences file. A key carries the string resource entry
 * name, never the numeric id, which another build may assign to a different string.
 *
 * The file is asked for at construction, which starts its load off the main thread when the activity is
 * injected, so the reads made later during composition find it in memory.
 */
@Singleton
class PreferencesWearSectionExpansionRepository @Inject constructor(
    @ApplicationContext private val context: Context
) : WearSectionExpansionRepository {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun isExpanded(screenKey: String, id: Int): Boolean = prefs.getBoolean(keyOf(screenKey, id), false)

    override fun setExpanded(screenKey: String, id: Int, expanded: Boolean) {
        prefs.edit().putBoolean(keyOf(screenKey, id), expanded).apply()
    }

    override fun forget(screenKey: String) {
        val prefix = prefixOf(screenKey)
        val editor = prefs.edit()
        prefs.all.keys.filter { it.startsWith(prefix) }.forEach { editor.remove(it) }
        editor.apply()
    }

    // The length keeps a screen key that extends another one from matching its prefix.
    private fun prefixOf(screenKey: String) = "${screenKey.length}:$screenKey:"

    private fun keyOf(screenKey: String, id: Int) = prefixOf(screenKey) + context.resources.getResourceEntryName(id)
}
