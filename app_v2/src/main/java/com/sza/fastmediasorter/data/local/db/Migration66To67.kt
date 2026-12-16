package com.sza.fastmediasorter.data.local.db

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

private const val SCHEMA_VERSION_FROM = 66
private const val SCHEMA_VERSION_TO = 67

/**
 * FMSAND-5615: adds `auto_sort_rules` table for persistent folder auto-sorting rules
 * with cascade foreign keys on `resources` and priority ordering indices.
 */
val MIGRATION_66_67 = object : Migration(SCHEMA_VERSION_FROM, SCHEMA_VERSION_TO) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `auto_sort_rules` (" +
                "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                "`name` TEXT NOT NULL, " +
                "`source_resource_id` INTEGER NOT NULL, " +
                "`priority_order` INTEGER NOT NULL, " +
                "`is_enabled` INTEGER NOT NULL, " +
                "`media_types_mask` INTEGER NOT NULL, " +
                "`name_pattern` TEXT, " +
                "`name_match_mode` TEXT NOT NULL, " +
                "`min_size_bytes` INTEGER, " +
                "`max_size_bytes` INTEGER, " +
                "`min_age_days` INTEGER, " +
                "`max_age_days` INTEGER, " +
                "`action` TEXT NOT NULL, " +
                "`target_resource_id` INTEGER NOT NULL, " +
                "`target_subfolder` TEXT, " +
                "`subfolder_mode` TEXT NOT NULL, " +
                "`created_at` INTEGER NOT NULL, " +
                "`updated_at` INTEGER NOT NULL, " +
                "FOREIGN KEY(`source_resource_id`) REFERENCES `resources`(`id`) ON UPDATE NO ACTION " +
                "ON DELETE CASCADE , " +
                "FOREIGN KEY(`target_resource_id`) REFERENCES `resources`(`id`) ON UPDATE NO ACTION " +
                "ON DELETE CASCADE )"
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `idx_auto_sort_source` ON `auto_sort_rules` (`source_resource_id`)"
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `idx_auto_sort_target` ON `auto_sort_rules` (`target_resource_id`)"
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `idx_auto_sort_source_priority` " +
                "ON `auto_sort_rules` (`source_resource_id`, `priority_order`)"
        )
    }
}
