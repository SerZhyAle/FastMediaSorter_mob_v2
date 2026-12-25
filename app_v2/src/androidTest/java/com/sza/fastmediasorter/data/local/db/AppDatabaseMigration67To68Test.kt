package com.sza.fastmediasorter.data.local.db

import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * FMSAND-5755: adds nullable `exchange_device_name` column to `resources` (schema 67 -> 68).
 * Existing rows survive with a null device name until synced from the directory.
 */
@RunWith(AndroidJUnit4::class)
class AppDatabaseMigration67To68Test {

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
    )

    @Test
    fun migrate67To68_addsExchangeDeviceNameAndPreservesExistingRows() {
        helper.createDatabase(TEST_DB, OLD_SCHEMA).use { old ->
            old.execSQL(insertResource(id = 1, name = "PHOTO"))
        }

        val db = helper.runMigrationsAndValidate(TEST_DB, NEW_SCHEMA, true, MIGRATION_67_68)

        db.query("SELECT name, exchange_device_name FROM resources ORDER BY id").use { cursor ->
            assertEquals("existing row must survive migration", 1, cursor.count)
            assertTrue(cursor.moveToFirst())
            assertEquals("PHOTO", cursor.getString(0))
            assertNull(cursor.getString(1))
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
            $id, '$name', 'sftp://192.168.1.10:2222/$name', 'SFTP', 15, 'NAME_ASC', 'LIST', 0, 0,
            0, 1, 10, 0, -1, 0,
            1, 0, 1, 1, 1, 0, 0,
            0, 1, 0, 0
        )
        """.trimIndent()

    private companion object {
        const val TEST_DB = "migration-test-67-to-68"
        const val OLD_SCHEMA = 67
        const val NEW_SCHEMA = 68
    }
}
