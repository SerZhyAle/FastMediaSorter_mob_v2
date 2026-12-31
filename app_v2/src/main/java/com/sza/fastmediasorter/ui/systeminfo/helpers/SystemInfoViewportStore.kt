package com.sza.fastmediasorter.ui.systeminfo.helpers

import android.content.Context
import androidx.core.content.edit
import com.sza.fastmediasorter.core.di.IoDispatcher
import com.sza.fastmediasorter.ui.systeminfo.model.SystemInfoListItem
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/** Where the report was scrolled to: the stable id of the first visible item and its offset from the list's top. */
data class SystemInfoViewportAnchor(val key: String, val offsetPx: Int)

/**
 * The stable identity of a list item for viewport memory: a header by its group key and a field by its group key
 * and label, never by position or by the localized group title. The empty state has none, so it is never an anchor.
 */
fun SystemInfoListItem.anchorKey(): String? = when (this) {
    is SystemInfoListItem.SectionHeader -> "$HEADER_PREFIX$stateKey"
    is SystemInfoListItem.Field -> "$FIELD_PREFIX$sectionKey/$label"
    is SystemInfoListItem.EmptyState -> null
}

/**
 * Index of the item that answers to [anchorKey]. A field that is no longer listed falls back to its group's header,
 * and an id that is gone altogether returns -1, so a retired group or a changed report restores nothing instead of
 * an unrelated place.
 */
fun List<SystemInfoListItem>.indexOfAnchor(anchorKey: String): Int {
    val exact = indexOfFirst { it.anchorKey() == anchorKey }
    if (exact >= 0 || !anchorKey.startsWith(FIELD_PREFIX)) return exact
    // A group key may itself contain a slash, so the owning header is found by prefix rather than by splitting.
    return indexOfFirst {
        it is SystemInfoListItem.SectionHeader && anchorKey.startsWith("$FIELD_PREFIX${it.stateKey}/")
    }
}

private const val HEADER_PREFIX = "h:"
private const val FIELD_PREFIX = "f:"

/**
 * Remembers the report's viewport as an anchor plus an offset across launches (COLLAPSIBLE-GROUP section 4 rule 7).
 * Restoring it is not an edit and writes nothing.
 */
class SystemInfoViewportStore @Inject constructor(
    @ApplicationContext private val appContext: Context,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {

    // Defer SharedPreferences open until an IO call so Hilt construction on main never hits disk.
    private val preferences by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        appContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
    }
    private val ioScope = CoroutineScope(SupervisorJob() + ioDispatcher)

    suspend fun load(): SystemInfoViewportAnchor? = withContext(ioDispatcher) {
        val key = preferences.getString(KEY_ANCHOR, null) ?: return@withContext null
        SystemInfoViewportAnchor(key, preferences.getInt(KEY_OFFSET, 0))
    }

    fun save(anchor: SystemInfoViewportAnchor) {
        ioScope.launch {
            preferences.edit { putString(KEY_ANCHOR, anchor.key).putInt(KEY_OFFSET, anchor.offsetPx) }
        }
    }

    private companion object {
        const val PREFERENCES_NAME = "system_info_viewport"
        const val KEY_ANCHOR = "anchor"
        const val KEY_OFFSET = "offset"
    }
}
