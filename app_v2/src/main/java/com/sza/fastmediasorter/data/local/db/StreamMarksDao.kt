package com.sza.fastmediasorter.data.local.db

import androidx.room.Dao
import androidx.room.Query

/** What STREAM-MARKS-SYNC asks the stream tables, one-shot because a Flow must not be collected in a transaction. */
@Dao
interface StreamMarksDao {

    /** Every row of the given channels; the bank and the user can each have one for the same channel. */
    @Query("SELECT * FROM stream_sources WHERE identityKey IN (:identityKeys) ORDER BY addedAt DESC")
    suspend fun sourcesByIdentities(identityKeys: List<String>): List<StreamSourceEntity>

    /**
     * Rule 8: an address is public when the published bank lists it, whatever it looks like. Only rows that can look
     * private at all are read, so a sync does not load the whole bank.
     */
    @Query(
        "SELECT url FROM stream_sources WHERE sourceOrigin = 'CATALOG' AND (instr(url, '?') > 0 " +
            "OR instr(url, '@') > 0 OR url LIKE '%/live/%' OR url LIKE '%/movie/%' OR url LIKE '%/series/%' " +
            "OR url LIKE '%/v2/b/%')"
    )
    suspend fun catalogUrlsWithPossibleSecrets(): List<String>

    @Query("SELECT NOT EXISTS(SELECT 1 FROM stream_sources)")
    suspend fun hasNoSource(): Boolean

    @Query("SELECT identityKey FROM stream_hidden_channels")
    suspend fun hiddenIdentities(): List<String>
}
