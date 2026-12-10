package com.sza.fastmediasorter.core.util

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * S4512: the single-slot memo behind [LocaleHelper.getLanguageForSnapshot]. One answer serves later
 * callers only while all three keys still match: the same [snapshot] object (compared by identity),
 * the same language revision, and a read younger than [ttlMs].
 *
 * It lives apart from [LocaleHelper] so its keys can be proven with a fake clock: the helper's own
 * instance is process-global, and in a Robolectric test the booted app's settings collectors call it
 * with their own snapshot, which takes the slot between any two calls the test makes.
 *
 * S5486: the lock is a [Mutex], not a monitor. Dozens of settings collectors map one emission at once
 * and wait for the first one's binder read; under `synchronized` each of them blocked a coroutine-pool
 * thread for that whole read, starving the Default and IO pools after every settings write.
 */
internal class SnapshotLanguageMemo(
    private val ttlMs: Long,
    private val clock: () -> Long,
) {
    private val mutex = Mutex()
    private var memoSnapshot: Any? = null
    private var memoRevision = 0
    private var memoReadAtMs = 0L
    private var memoLanguage: String? = null

    suspend fun getOrRead(snapshot: Any, revision: Int, read: () -> String): String = mutex.withLock {
        val now = clock()
        memoizedOrNull(snapshot, revision, now) ?: read().also { language ->
            memoSnapshot = snapshot
            memoRevision = revision
            memoReadAtMs = now
            memoLanguage = language
        }
    }

    /** The caller holds [mutex]. */
    private fun memoizedOrNull(snapshot: Any, revision: Int, now: Long): String? = memoLanguage.takeIf {
        memoSnapshot === snapshot && memoRevision == revision && now - memoReadAtMs < ttlMs
    }
}
