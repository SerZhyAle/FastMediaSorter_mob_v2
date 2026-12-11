package com.sza.fastmediasorter.domain.usecase.streams

import com.sza.fastmediasorter.core.playback.resilience.StreamChannelOwnership
import com.sza.fastmediasorter.data.local.db.StreamSourceEntity
import com.sza.fastmediasorter.data.repository.StreamSourceRepository
import com.sza.fastmediasorter.data.util.StreamChannelIdentity
import javax.inject.Inject

/**
 * S5508, STREAM-BANK 2.17 item AK: reversibly hides a catalog channel (never a user-owned or
 * unknown channel) and restores hidden channels without mutating pins, order, collections, or history.
 */
class HideStreamSourceUseCase @Inject constructor(
    private val repository: StreamSourceRepository,
) {
    /** Hides [source] only when ownership is [StreamChannelOwnership.CATALOG]; returns whether hidden. */
    suspend fun hide(source: StreamSourceEntity): Boolean {
        if (StreamChannelOwnership.of(source.sourceOrigin) != StreamChannelOwnership.CATALOG) {
            return false
        }
        val identity = source.identityKey.ifBlank { StreamChannelIdentity.of(source.url) }
        repository.hideByIdentity(identity)
        return true
    }

    suspend fun unhide(source: StreamSourceEntity) {
        val identity = source.identityKey.ifBlank { StreamChannelIdentity.of(source.url) }
        repository.unhide(identity)
    }

    suspend fun unhideAll() = repository.unhide()
}
