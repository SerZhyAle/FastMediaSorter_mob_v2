package com.sza.fastmediasorter.domain.tourist

/**
 * FMSAND-5666: hikes the paired watch saved and the phone has not imported yet.
 *
 * Bound per source set: the companion build reads the watch's pending Data Items, every other build
 * binds a no-op, so `main` carries no flavor check.
 */
interface WatchHikeInbox {

    /** Imports every pending watch hike into the Hike Log and acknowledges them to the watch. */
    suspend fun pull()
}
