package com.sza.fastmediasorter.ui.player.helpers

import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/**
 * S4863: the text font size a user chose by swipe, remembered per file path so a note re-opens at the
 * size it was last read or edited at.
 *
 * Its own SharedPreferences file, backed by a process-wide in-memory cache populated once on IO so
 * UI callers never trigger main-thread DiskReadViolation; Room is deliberately not used because a
 * per-file size is not worth a schema change.
 *
 * Keys are the [com.sza.fastmediasorter.domain.model.MediaFile.path] the viewer was opened with, values
 * are the size in sp. An absent entry means "never resized" and leaves the present auto-fit logic alone.
 */
object TextFontScalePrefs {

    private const val FILE_NAME = "text_font_scale"

    private val cache = ConcurrentHashMap<String, Float>()
    private val loadLock = Any()

    @Volatile
    private var loaded = false

    @Volatile
    private var cachedPrefs: SharedPreferences? = null

    fun isLoaded(): Boolean = loaded

    /** Non-blocking in-memory lookup; returns null when the file has no cached entry or prefs are not loaded yet. */
    fun getCached(path: String): Float? = if (path.isBlank()) null else cache[path]

    /** Updates the in-memory cache synchronously before an async [set] reaches disk. */
    fun setInMemory(path: String, sizeSp: Float) {
        if (path.isNotBlank()) cache[path] = sizeSp
    }

    suspend fun get(
        ctx: Context,
        path: String,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ): Float? = when {
        path.isBlank() -> null
        loaded -> cache[path]
        else -> withContext(ioDispatcher) {
            ensureLoadedOnIo(ctx)
            cache[path]
        }
    }

    suspend fun set(
        ctx: Context,
        path: String,
        sizeSp: Float,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) {
        if (path.isBlank()) return
        cache[path] = sizeSp
        withContext(ioDispatcher) {
            ensureLoadedOnIo(ctx).edit().putFloat(path, sizeSp).apply()
        }
    }

    /**
     * Carries the entry of a note saved for the first time to its final path: a deferred new note is typed
     * under a staging path and only gets its real one on Save, so without this the size chosen while
     * typing would be lost at the first save.
     */
    suspend fun move(
        ctx: Context,
        fromPath: String,
        toPath: String,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) {
        if (fromPath.isBlank() || toPath.isBlank() || fromPath == toPath) return
        withContext(ioDispatcher) {
            val prefs = ensureLoadedOnIo(ctx)
            val size = cache.remove(fromPath) ?: return@withContext
            cache[toPath] = size
            prefs.edit().remove(fromPath).putFloat(toPath, size).apply()
        }
    }

    private fun ensureLoadedOnIo(ctx: Context): SharedPreferences {
        cachedPrefs?.takeIf { loaded }?.let { return it }
        return synchronized(loadLock) {
            cachedPrefs?.takeIf { loaded }?.let { return@synchronized it }
            val prefs = ctx.applicationContext.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)
            for ((key, value) in prefs.all) {
                if (value is Float) cache.putIfAbsent(key, value)
            }
            cachedPrefs = prefs
            loaded = true
            prefs
        }
    }

    @VisibleForTesting
    internal fun resetForTests() {
        synchronized(loadLock) {
            cache.clear()
            cachedPrefs = null
            loaded = false
        }
    }
}
