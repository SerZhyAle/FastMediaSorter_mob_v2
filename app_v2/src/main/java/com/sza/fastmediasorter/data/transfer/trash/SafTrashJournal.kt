package com.sza.fastmediasorter.data.transfer.trash

import android.content.Context
import com.google.gson.Gson
import com.google.gson.JsonParseException
import com.google.gson.annotations.SerializedName
import com.google.gson.reflect.TypeToken
import dagger.hilt.android.qualifiers.ApplicationContext
import timber.log.Timber
import java.lang.reflect.Type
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

    // Pinned wire names: the journal is Gson JSON in SharedPreferences, so a field R8 renames in the next
    // release would no longer read back after an update inside the trash window.
    data class Entry(
        @SerializedName("originalUri") val originalUri: String,
        @SerializedName("parentUri") val parentUri: String,
        @SerializedName("trashedUri") val trashedUri: String,
        @SerializedName("containerUri") val containerUri: String,
        @SerializedName("snapshotUri") val snapshotUri: String,
        @SerializedName("timestampMs") val timestampMs: Long,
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
            gson.fromJson<List<Entry>>(json, ENTRY_LIST_TYPE).orEmpty().filter(::isComplete)
        } catch (e: JsonParseException) {
            // A journal that no longer parses can only strand trash; starting empty loses Undo for the
            // current window, never a file.
            Timber.w(e, "SafTrashJournal: unreadable journal, starting empty")
            emptyList()
        }
    }

    // Gson fills an absent field with null behind Kotlin's nullability, so a journal written under an
    // older field mapping reads back without addresses, and Uri.parse(null) would throw in cleanup.
    private fun isComplete(entry: Entry): Boolean =
        listOf<String?>(entry.originalUri, entry.parentUri, entry.trashedUri, entry.containerUri, entry.snapshotUri)
            .none { it == null }

    private companion object {
        const val PREFS_NAME = "saf_trash_journal"
        const val KEY_ENTRIES = "entries"

        // getParameterized, not an anonymous TypeToken subclass: R8 strips the subclass's generic
        // signature and the class initializer throws in the release build (S3068).
        val ENTRY_LIST_TYPE: Type = TypeToken.getParameterized(List::class.java, Entry::class.java).type
    }
}
