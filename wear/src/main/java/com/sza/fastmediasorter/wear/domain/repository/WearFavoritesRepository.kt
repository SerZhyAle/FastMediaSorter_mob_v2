package com.sza.fastmediasorter.wear.domain.repository

import com.sza.fastmediasorter.wear.domain.model.WearFavoriteDeltaItem
import com.sza.fastmediasorter.wear.domain.model.WearFavoriteRecord

interface WearFavoritesRepository {
    suspend fun addFavorite(sourceId: String, filePath: String)

    /**
     * S1846: marks a file and remembers enough about it to draw and reopen it later.
     *
     * The two-string [addFavorite] above stays: a caller that knows only the pair - the delta replay from
     * the phone, for one - would otherwise have to invent a display name.
     */
    suspend fun addFavorite(record: WearFavoriteRecord)

    /** S1846: every favourite on this watch, records and pre-record entries alike, newest write last. */
    suspend fun getFavorites(): List<WearFavoriteRecord>
    suspend fun removeFavorite(sourceId: String, filePath: String)
    suspend fun isFavorite(sourceId: String, filePath: String): Boolean
    suspend fun getPendingDelta(): List<WearFavoriteDeltaItem>

    /**
     * S3974: drops only the [sent] entries, re-reading the queue under the write lock, so a toggle
     * queued while the send was in flight stays queued for the next one.
     */
    suspend fun removeSentDelta(sent: List<WearFavoriteDeltaItem>)

    /**
     * Mirrors the phone's stream stars: adds [added], drops the stream hearts whose folded identity is in
     * [removed], queues nothing, and leaves alone a channel whose own change is still waiting to be sent.
     */
    suspend fun applyPhoneStreamStars(added: List<WearFavoriteRecord>, removed: Set<String>)

    /**
     * The same for the result of a marks sync, which has already seen the watch's own changes: a queued change
     * does not hold its channel back. Queues nothing.
     */
    suspend fun applySyncedStreamStars(added: List<WearFavoriteRecord>, removed: Set<String>)
}
