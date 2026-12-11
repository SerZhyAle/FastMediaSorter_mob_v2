package com.sza.fastmediasorter.core.playback.resilience

/**
 * S5508, STREAM-BANK 2.17 item AK: ownership of a failing stream channel determines the fourth action
 * on the failure dialog:
 * - [CATALOG]: reversible local Hide (never Delete).
 * - [USER_OWNED]: manually added or playlist-imported channel; offers confirmed Delete.
 * - [UNKNOWN]: ownership cannot be established; neither Hide nor Delete is offered.
 */
enum class StreamChannelOwnership {
    CATALOG,
    USER_OWNED,
    UNKNOWN,
    ;

    companion object {
        private const val ORIGIN_CATALOG = "CATALOG"
        private const val ORIGIN_MANUAL = "MANUAL"
        private const val ORIGIN_IMPORTED = "IMPORTED"

        fun of(sourceOrigin: String?): StreamChannelOwnership = when (sourceOrigin) {
            ORIGIN_CATALOG -> CATALOG
            ORIGIN_MANUAL, ORIGIN_IMPORTED -> USER_OWNED
            else -> UNKNOWN
        }
    }
}
