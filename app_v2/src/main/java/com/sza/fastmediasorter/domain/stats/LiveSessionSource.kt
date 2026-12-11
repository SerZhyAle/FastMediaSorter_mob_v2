package com.sza.fastmediasorter.domain.stats

/**
 * Read side of the foreground session that has not ended yet (S5349). A session is persisted only
 * when the app leaves the foreground, so a dashboard opened inside it would otherwise show totals
 * that stop at the previous exit.
 */
interface LiveSessionSource {
    /** Active millis of the running foreground session, or null when none is running. */
    fun liveSessionMs(): Long?
}
