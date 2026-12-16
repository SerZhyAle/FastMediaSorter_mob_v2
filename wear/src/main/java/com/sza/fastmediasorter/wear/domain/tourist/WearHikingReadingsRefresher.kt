package com.sza.fastmediasorter.wear.domain.tourist

/**
 * FMSAND-5669: asks every surface showing a hiking reading to redraw now, so the face catches up the
 * moment the wearer leaves Tourist instead of at the next poll.
 *
 * Bound per flavor: the stand-alone hiking sources exist only in the sideload build, and naming them
 * from shared code would need the flavor check CLAUDE.md Rule 14 bans.
 */
interface WearHikingReadingsRefresher {
    fun requestRefresh()
}
