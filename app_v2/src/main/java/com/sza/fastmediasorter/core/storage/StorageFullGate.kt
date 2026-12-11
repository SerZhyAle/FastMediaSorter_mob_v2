package com.sza.fastmediasorter.core.storage

import android.content.Context
import android.database.sqlite.SQLiteDiskIOException
import android.database.sqlite.SQLiteFullException
import android.os.StatFs
import timber.log.Timber
import java.util.Locale

/**
 * Process-wide "the data partition is full" switch. While it is active the Application skips its
 * startup work and MainActivity forwards to the storage-full screen, because every one of those
 * paths opens the database and a full disk turns each launch into a crash.
 */
object StorageFullGate {

    // SQLite needs a 32 KiB shared-memory file just to open in WAL mode; below this floor even that fails.
    private const val MIN_FREE_BYTES = 2L * 1024 * 1024
    private const val MAX_CAUSE_DEPTH = 8
    private val NO_SPACE_MARKERS = listOf("enospc", "no space left", "sqlite_full", "disk is full")

    @Volatile
    var isActive: Boolean = false
        private set

    fun activate(reason: String) {
        if (!isActive) Timber.w("StorageFullGate: active - %s", reason)
        isActive = true
    }

    /** True when the app's data partition still has room to open the database. Never throws. */
    fun hasRoomToStart(context: Context): Boolean = freeBytes(context)?.let { it >= MIN_FREE_BYTES } ?: true

    /** Activates the gate when the partition is below the floor; returns the resulting gate state. */
    fun probe(context: Context): Boolean {
        if (!hasRoomToStart(context)) activate("free space below $MIN_FREE_BYTES bytes")
        return isActive
    }

    /**
     * A disk I/O error is only blamed on a full disk when the partition really is low: the same
     * exception also reports failing flash, and a "storage full" screen would mislead that user.
     */
    fun isStorageExhausted(context: Context, error: Throwable): Boolean {
        val chain = generateSequence(error) { it.cause }.take(MAX_CAUSE_DEPTH).toList()
        if (chain.any { it is SQLiteFullException || hasNoSpaceMarker(it) }) return true
        return chain.any { it is SQLiteDiskIOException } && !hasRoomToStart(context)
    }

    private fun hasNoSpaceMarker(error: Throwable): Boolean {
        val message = error.message.orEmpty().lowercase(Locale.ROOT)
        return NO_SPACE_MARKERS.any { message.contains(it) }
    }

    private fun freeBytes(context: Context): Long? =
        try {
            StatFs(context.filesDir.absolutePath).availableBytes
        } catch (e: IllegalArgumentException) {
            Timber.w(e, "StorageFullGate: StatFs failed, assuming room")
            null
        }
}
