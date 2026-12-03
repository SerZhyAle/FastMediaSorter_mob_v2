package com.sza.fastmediasorter.data.repository

import android.content.Context
import com.sza.fastmediasorter.domain.repository.ProgramLaunch
import com.sza.fastmediasorter.domain.repository.ProgramLaunchHistoryRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * S5143: one long per route key in a private preferences file - the strategic spec rules out a schema change, and
 * the set is bounded by the number of programs, so a table would buy nothing.
 */
@Singleton
class ProgramLaunchHistoryRepositoryImpl @Inject constructor(
    @param:ApplicationContext private val context: Context,
) : ProgramLaunchHistoryRepository {

    private val prefs by lazy { context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }

    // Read-trim-write must not interleave, or two launches could each keep the other's evicted key.
    private val writeMutex = Mutex()

    override suspend fun record(routeKey: String, atMillis: Long) = withContext(Dispatchers.IO) {
        writeMutex.withLock {
            val stale = readAll()
                .filterNot { it.routeKey == routeKey }
                .drop(MAX_ENTRIES - 1)
            prefs.edit().apply {
                stale.forEach { remove(it.routeKey) }
                putLong(routeKey, atMillis)
            }.apply()
        }
    }

    override suspend fun recent(limit: Int): List<ProgramLaunch> = withContext(Dispatchers.IO) {
        readAll().take(limit)
    }

    private fun readAll(): List<ProgramLaunch> =
        prefs.all.mapNotNull { (key, value) -> (value as? Long)?.let { ProgramLaunch(key, it) } }
            .sortedByDescending { it.lastLaunchedAt }

    private companion object {
        const val PREFS_NAME = "program_launch_history"
        const val MAX_ENTRIES = 32
    }
}
