package com.sza.fastmediasorter.data.local.db

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

private const val SCHEMA_VERSION_FROM = 65
private const val SCHEMA_VERSION_TO = 66

/**
 * S5508, STREAM-BANK 2.17: adds reversible hidden-channel state (`stream_hidden_channels`) and
 * durable play history (`stream_user_state.lastPlayedAt`) so hiding a catalog channel preserves pins,
 * order, collections, and history across bank refreshes and omissions. Pre-2.17 deletions are never
 * retroactively read as hidden.
 */
val MIGRATION_65_66 = object : Migration(SCHEMA_VERSION_FROM, SCHEMA_VERSION_TO) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `stream_hidden_channels` " +
                "(`identityKey` TEXT NOT NULL, `hiddenAt` INTEGER NOT NULL, PRIMARY KEY(`identityKey`))"
        )
        db.execSQL("ALTER TABLE `stream_user_state` ADD COLUMN `lastPlayedAt` INTEGER")
        db.execSQL(
            "UPDATE `stream_user_state` SET `lastPlayedAt` = (" +
                "SELECT MAX(s.`lastPlayedAt`) FROM `stream_sources` s " +
                "WHERE s.`identityKey` = `stream_user_state`.`identityKey`" +
                ") WHERE `lastPlayedAt` IS NULL"
        )
    }
}
