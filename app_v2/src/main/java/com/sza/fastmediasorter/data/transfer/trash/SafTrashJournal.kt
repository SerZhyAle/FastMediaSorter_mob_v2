package com.sza.fastmediasorter.data.transfer.trash

import android.content.Context
import com.google.gson.Gson
import com.google.gson.JsonParseException
import com.google.gson.reflect.TypeToken
import dagger.hilt.android.qualifiers.ApplicationContext
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Where every document-tree trash entry came from. A moved document can no longer name its former
 * parent to the provider, and the snapshot lives under that parent, so restore and cleanup read the
 * addresses recorded at trash time instead of searching. Kept out of Room on purpose: the entries live
 * only as long as the five-minute trash window plus one cleanup pass.
 */
@Singleton
class SafTrashJournal @Inject constructor(
    @param:ApplicationContext private val context: Context,
) {

    data class Entry(
        val originalUri: String,
        val parentUri: String,
        val trashedUri: String,
        val containerUri: String,
        val snapshotUri: String,
        val timestampMs: Long,
    )

    private val gson = Gson()
    private val lock = Any()
    private val prefs by lazy { context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }

    fun add(entry: Entry) = mutate { it + entry }

    fun remove(entry: Entry) = mutate { entries -> entries.filterNot { it == entry } }

    fun removeSnapshot(snapshotUri: String) = mutate { entries -> entries.filterNot { it.snapshotUri == snapshotUri } }

    fun removeContainer(containerUri: String) =
        mutate { entries -> entries.filterNot { it.containerUri == containerUri } }

    /** The newest entry for [originalUri] not younger than the operation that asks for it. */
    fun findNewest(originalUri: String, notAfterMs: Long): Entry? =
        read().filter { it.originalUri == originalUri && it.timestampMs <= notAfterMs }.maxByOrNull { it.timestampMs }

    fun containers(): Set<String> = read().mapTo(linkedSetOf()) { it.containerUri }

    fun entriesIn(containerUri: String): List<Entry> = read().filter { it.containerUri == containerUri }

    private fun mutate(change: (List<Entry>) -> List<Entry>) = synchronized(lock) {
        prefs.edit().putString(KEY_ENTRIES, gson.toJson(change(readLocked()))).apply()
    }

    private fun read(): List<Entry> = synchronized(lock) { readLocked() }

    private fun readLocked(): List<Entry> {
        val json = prefs.getString(KEY_ENTRIES, null) ?: return emptyList()
        return try {
            gson.fromJson<List<Entry>>(json, ENTRY_LIST_TYPE).orEmpty()
        } catch (e: JsonParseException) {
            // A journal that no longer parses can only strand trash; starting empty loses Undo for the
            // current window, never a file.
            Timber.w(e, "SafTrashJournal: unreadable journal, starting empty")
            emptyList()
        }
    }

    private companion object {
        const val PREFS_NAME = "saf_trash_journal"
        const val KEY_ENTRIES = "entries"
        val ENTRY_LIST_TYPE = object : TypeToken<List<Entry>>() {}.type
    }
}
