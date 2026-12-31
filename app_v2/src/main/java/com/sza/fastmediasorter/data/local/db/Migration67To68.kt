package com.sza.fastmediasorter.data.local.db

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

private const val SCHEMA_VERSION_FROM = 67
private const val SCHEMA_VERSION_TO = 68

/**
 * FMSAND-5755: adds nullable `exchange_device_name` column to `resources` so exchange-attached
 * folders keep their friendly peer device label across restarts without an open directory stream.
 */
val MIGRATION_67_68 = object : Migration(SCHEMA_VERSION_FROM, SCHEMA_VERSION_TO) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `resources` ADD COLUMN `exchange_device_name` TEXT DEFAULT NULL")
    }
}
