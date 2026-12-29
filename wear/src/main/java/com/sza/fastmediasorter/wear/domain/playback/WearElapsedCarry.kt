package com.sza.fastmediasorter.wear.domain.playback

/**
 * FMSAND-6099: how long a live source was listened to on players that no longer exist. Every new player starts
 * its clock at zero and a live source cannot be sought back, so this time travels beside the position.
 * No carry at all stands for a seekable item, which resumes by its position.
 */
data class WearElapsedCarry(val carriedMs: Long = 0L) {
    fun elapsedAt(playerPositionMs: Long): Long = carriedMs + playerPositionMs.coerceAtLeast(0L)
}
