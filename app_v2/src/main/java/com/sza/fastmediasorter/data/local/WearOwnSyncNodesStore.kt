package com.sza.fastmediasorter.data.local

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject

/** The watches, by Data Layer node id, that sync their stream marks over their own server entry. */
class WearOwnSyncNodesStore @Inject constructor(@ApplicationContext private val context: Context) {

    private val prefs by lazy { context.getSharedPreferences(FILE, Context.MODE_PRIVATE) }

    fun all(): Set<String> = prefs.getStringSet(KEY, null).orEmpty().toSet()

    fun set(nodeId: String, isOwnSync: Boolean) {
        val next = if (isOwnSync) all() + nodeId else all() - nodeId
        prefs.edit().putStringSet(KEY, next).apply()
    }

    private companion object {
        const val FILE = "wear_marks_way"
        const val KEY = "own_sync_nodes"
    }
}
