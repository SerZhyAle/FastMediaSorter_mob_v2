package com.sza.fastmediasorter.data.local.db

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

private const val SCHEMA_VERSION_FROM = 64
private const val SCHEMA_VERSION_TO = 65

/**
 * S5115, SOURCE-PIN 0.1 rule 3: whether a resource is PIN protected is stored apart from the PIN, so a row that
 * loses the PIN stays locked instead of reading as open.
 *
 * Every row carrying a PIN today is marked; a row without one stays unprotected, as it always was.
 */
val MIGRATION_64_65 = object : Migration(SCHEMA_VERSION_FROM, SCHEMA_VERSION_TO) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `resources` ADD COLUMN `pin_required` INTEGER NOT NULL DEFAULT 0")
        db.execSQL("UPDATE `resources` SET `pin_required` = 1 WHERE TRIM(IFNULL(`accessPin`, '')) != ''")
    }
}
