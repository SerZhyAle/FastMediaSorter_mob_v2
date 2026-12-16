package com.sza.fastmediasorter.data.remote.sftp.server

import android.net.Uri
import android.os.SystemClock

/**
 * The last few answers one SAF tree's provider gave, keyed by the queried uri and good for [TTL_MS].
 *
 * An SFTP client stats a file before it opens it, and every path is resolved folder by folder; without
 * this each of those steps repeats a whole-folder query. Entries are short-lived because nothing
 * announces a change another app makes in the folder.
 *
 * All sessions of the server share one instance from their own threads. [generation] keeps the answer
 * of a query that was already running when something changed from being stored as the current state.
 */
internal class SafListingCache(private val now: () -> Long = SystemClock::elapsedRealtime) {

    private class Listing(val rows: List<SafDocumentRow>, val takenAtMs: Long)

    private val lock = Any()
    private val listings = LinkedHashMap<Uri, Listing>()
    private val openWriters = HashMap<Uri, Int>()
    private var generation = 0L

    /** The rows last read from [source], or null when there are none recent enough. */
    fun recall(source: Uri): List<SafDocumentRow>? = synchronized(lock) {
        listings.values.removeAll { now() - it.takenAtMs >= TTL_MS }
        listings[source]?.rows
    }

    /** Runs [query] and keeps its rows for [recall]; a query that throws leaves nothing behind. */
    fun refresh(source: Uri, query: () -> List<SafDocumentRow>): List<SafDocumentRow> {
        val takenAtMs = now()
        val startedIn = synchronized(lock) { generation }
        val rows = query()
        synchronized(lock) {
            if (generation == startedIn && source !in openWriters) {
                // Removed first so that the map stays ordered oldest to newest.
                listings.remove(source)
                listings[source] = Listing(rows, takenAtMs)
                if (listings.size > MAX_LISTINGS) listings.remove(listings.keys.first())
            }
        }
        return rows
    }

    fun forget(source: Uri) {
        synchronized(lock) {
            generation++
            listings.remove(source)
        }
    }

    /** For a change that can alter document ids below the changed entry, such as a folder rename. */
    fun clear() {
        synchronized(lock) {
            generation++
            listings.clear()
        }
    }

    /** Nothing read from [source] is kept until [writeEnded]: a file being written has no settled size. */
    fun writeStarted(source: Uri) {
        synchronized(lock) {
            openWriters[source] = (openWriters[source] ?: 0) + 1
            forget(source)
        }
    }

    fun writeEnded(source: Uri) {
        synchronized(lock) {
            val remaining = (openWriters[source] ?: 1) - 1
            if (remaining > 0) openWriters[source] = remaining else openWriters.remove(source)
            forget(source)
        }
    }

    companion object {
        const val TTL_MS = 5_000L

        /** Enough for the folders along one deep path plus a second client working elsewhere. */
        const val MAX_LISTINGS = 8
    }
}
