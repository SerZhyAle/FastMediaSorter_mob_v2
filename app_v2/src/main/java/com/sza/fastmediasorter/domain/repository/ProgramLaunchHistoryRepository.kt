package com.sza.fastmediasorter.domain.repository

/** One program started from an app surface, and when it last was. */
data class ProgramLaunch(val routeKey: String, val lastLaunchedAt: Long)

/**
 * S5143: program launches from the main programs menu, the programs panel and the quick-access panel.
 *
 * Kept apart from [LauncherJournalRepository] on purpose (strategic ADR-4): that journal is what the user opened
 * from the launcher and drives the taskbar recents and their "most used" order, so writing these launches into it
 * would change that surface. Only the app-icon shortcut publisher reads this record.
 */
interface ProgramLaunchHistoryRepository {

    suspend fun record(routeKey: String, atMillis: Long)

    /** Newest first. */
    suspend fun recent(limit: Int): List<ProgramLaunch>
}
