package com.sza.fastmediasorter.data.local.db

import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * FMSAND-5615: validates schema 66 -> 67 adding `auto_sort_rules` with cascade foreign keys
 * on `resources` while keeping existing resource rows intact.
 */
@RunWith(AndroidJUnit4::class)
class AppDatabaseMigration66To67Test {

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
    )

    @Test
    fun migrate66To67_preservesResourcesAndCreatesAutoSortRulesTable() {
        helper.createDatabase(TEST_DB, OLD_SCHEMA).use { old ->
            old.execSQL(insertResource(id = SOURCE_ID, name = "Downloads"))
            old.execSQL(insertResource(id = TARGET_ID, name = "Pictures"))
        }

        val db = helper.runMigrationsAndValidate(TEST_DB, NEW_SCHEMA, true, MIGRATION_66_67)

        db.query("SELECT COUNT(*) FROM resources").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(EXPECTED_RESOURCE_COUNT, cursor.getInt(0))
        }
        db.query("SELECT COUNT(*) FROM auto_sort_rules").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(0, cursor.getInt(0))
        }
        db.execSQL(
            """
            INSERT INTO auto_sort_rules (
                name, source_resource_id, priority_order, is_enabled, media_types_mask,
                name_pattern, name_match_mode, min_size_bytes, max_size_bytes, min_age_days,
                max_age_days, action, target_resource_id, target_subfolder, subfolder_mode,
                created_at, updated_at
            ) VALUES (
                'Screenshots', $SOURCE_ID, 0, 1, 1,
                'Screenshot', 'STARTS_WITH', NULL, NULL, NULL,
                NULL, 'MOVE', $TARGET_ID, 'Screenshots', 'YEAR_MONTH',
                $CREATED_AT, $CREATED_AT
            )
            """.trimIndent(),
        )
        db.query("SELECT name, target_subfolder FROM auto_sort_rules").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals("Screenshots", cursor.getString(0))
            assertEquals("Screenshots", cursor.getString(1))
        }
        db.close()
    }

    private fun insertResource(id: Int, name: String) =
        """
        INSERT INTO resources (
            id, name, path, type, supportedMediaTypesFlags, sortMode, displayMode, lastScrollPosition, fileCount,
            subfolderCount, lastAccessedDate, slideshowInterval, isDestination, destinationOrder, destinationColor,
            isWritable, isReadOnly, isAvailable, createdDate, scanSubdirectories, disableThumbnails, allFiles,
            showHiddenFiles, showSubfoldersAsItems, displayOrder, rememberFileList
        ) VALUES (
            $id, '$name', '/storage/emulated/0/$name', 'LOCAL', 15, 'NAME_ASC', 'LIST', 0, 0,
            0, 1, 10, 0, -1, 0,
            1, 0, 1, 1, 0, 0, 0,
            0, 0, 0, 0
        )
        """.trimIndent()

    private companion object {
        const val TEST_DB = "migration-test-66-to-67"
        const val OLD_SCHEMA = 66
        const val NEW_SCHEMA = 67
        const val SOURCE_ID = 1
        const val TARGET_ID = 2
        const val EXPECTED_RESOURCE_COUNT = 2
        const val CREATED_AT = 1_700_000_000_000L
    }
}
