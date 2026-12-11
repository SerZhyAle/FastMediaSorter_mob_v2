package com.sza.fastmediasorter.data.local.db

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * S5508, STREAM-BANK 2.17 item AK: reversible local hide marker for a catalog stream channel.
 *
 * Keyed by [identityKey] so hiding survives bank refreshes, temporary omissions, and re-issued row
 * ids without modifying `stream_sources`, pins, order, collections, or play history. Deliberately
 * stored in its own table rather than on `stream_user_state` so probe-outcome writes do not
 * invalidate [StreamSourceDao.observeAll] (preserving S1502).
 */
@Entity(tableName = "stream_hidden_channels")
data class StreamHiddenChannelEntity(
    @PrimaryKey
    val identityKey: String,
    val hiddenAt: Long,
)
