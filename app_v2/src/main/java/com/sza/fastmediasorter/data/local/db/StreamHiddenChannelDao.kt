package com.sza.fastmediasorter.data.local.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

/**
 * S5508, STREAM-BANK 2.17: data access for locally hidden catalog stream channels.
 */
@Dao
interface StreamHiddenChannelDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun hide(entry: StreamHiddenChannelEntity)

    @Query("DELETE FROM stream_hidden_channels WHERE identityKey = :identityKey")
    suspend fun unhide(identityKey: String)

    @Query("DELETE FROM stream_hidden_channels")
    suspend fun unhideAll()

    @Query("SELECT identityKey FROM stream_hidden_channels")
    fun observeHiddenIdentities(): Flow<List<String>>

    @Query("SELECT EXISTS(SELECT 1 FROM stream_hidden_channels WHERE identityKey = :identityKey)")
    suspend fun isHidden(identityKey: String): Boolean
}
