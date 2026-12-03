package com.sza.fastmediasorter.wear.ui.common

import android.content.Context

/** Where a screen was scrolled to: the stable id of the list row at the center and the offset within it. */
data class WearViewportAnchor(val key: String, val offset: Int)

/**
 * Remembers a screen's viewport across process death as an anchor plus an offset (COLLAPSIBLE-GROUP section 4
 * rule 7), never as a row index, so a changed screen size or retired section moves the viewport to nothing
 * rather than to an unrelated row.
 *
 * Only for a list whose rows carry [WearSettingsItem.keys]. [WearListPositionStore] stays in memory for every
 * other list, because an index restored into content that changed between launches points at a different row.
 */
class WearViewportStore(context: Context) {

    private val preferences = context.applicationContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    // The screen key's length prefixes the name so one key that is a prefix of another cannot collide.
    private fun keyName(screenKey: String) = "${screenKey.length}:$screenKey:anchor"

    private fun offsetName(screenKey: String) = "${screenKey.length}:$screenKey:offset"

    fun hasSaved(screenKey: String): Boolean = preferences.getString(keyName(screenKey), null) != null

    fun load(screenKey: String): WearViewportAnchor? =
        preferences.getString(keyName(screenKey), null)?.let { key ->
            WearViewportAnchor(key, preferences.getInt(offsetName(screenKey), 0))
        }

    fun save(screenKey: String, anchor: WearViewportAnchor) {
        preferences.edit()
            .putString(keyName(screenKey), anchor.key)
            .putInt(offsetName(screenKey), anchor.offset)
            .apply()
    }

    private companion object {
        const val PREFERENCES_NAME = "wear_viewport"
    }
}

/** The identities a packed row answers to: the keys of every item it holds, in order. */
fun rowAnchorKeys(row: List<WearSettingsItem>): List<String> = row.flatMap { it.keys }

/**
 * Index of the first row that answers to [anchorKey], or -1 when none does. Rows are searched whole because the
 * same item may land in a different row once the screen width or the open sections change the packing.
 */
fun findAnchorRow(rowKeys: List<List<String>>, anchorKey: String): Int =
    rowKeys.indexOfFirst { anchorKey in it }
