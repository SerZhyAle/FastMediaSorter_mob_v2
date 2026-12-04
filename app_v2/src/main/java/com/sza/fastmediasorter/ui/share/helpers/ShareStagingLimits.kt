package com.sza.fastmediasorter.ui.share.helpers

/** S5123: what the receiver takes from one share; declared in `docs/contracts/SYSTEM-SHARING.md`. */
data class ShareStagingLimits(
    val maxItems: Int = DEFAULT_MAX_ITEMS,
    val maxTotalBytes: Long = DEFAULT_MAX_TOTAL_BYTES,
    val freeSpaceReserveBytes: Long = DEFAULT_FREE_SPACE_RESERVE_BYTES,
) {
    companion object {
        const val DEFAULT_MAX_ITEMS = 500
        const val DEFAULT_MAX_TOTAL_BYTES = 8L * 1024 * 1024 * 1024
        const val DEFAULT_FREE_SPACE_RESERVE_BYTES = 256L * 1024 * 1024
    }
}
