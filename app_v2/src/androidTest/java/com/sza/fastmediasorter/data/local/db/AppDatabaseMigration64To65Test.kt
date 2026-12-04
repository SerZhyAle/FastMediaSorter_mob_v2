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
 * S5115: the PIN protection marker of `resources` (schema 64 -> 65). A row with a PIN at 64 must come out marked
 * and keep it; a row without one stays open.
 */
@RunWith(AndroidJUnit4::class)
class AppDatabaseMigration64To65Test {

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
    )

    @Test
    fun migrate64To65_marksOnlyResourcesThatCarryAPin() {
        helper.createDatabase(TEST_DB, 64).use { old ->
            old.execSQL(insertResource(id = 1, pin = "'$PIN'"))
            old.execSQL(insertResource(id = 2, pin = "NULL"))
        }

        val db = helper.runMigrationsAndValidate(TEST_DB, 65, true, MIGRATION_64_65)

        db.query("SELECT accessPin, pin_required FROM resources ORDER BY id").use { cursor ->
            assertEquals("both pre-migration rows must survive", 2, cursor.count)
            assertTrue(cursor.moveToFirst())
            assertEquals(PIN, cursor.getString(0))
            assertEquals(1, cursor.getInt(1))
            assertTrue(cursor.moveToNext())
            assertEquals(0, cursor.getInt(1))
        }
        db.close()
    }

    private fun insertResource(id: Int, pin: String) =
        """
        INSERT INTO resources (
            id, name, path, type, supportedMediaTypesFlags, sortMode, displayMode, lastScrollPosition, fileCount,
            subfolderCount, lastAccessedDate, slideshowInterval, isDestination, destinationOrder, destinationColor,
            isWritable, isReadOnly, isAvailable, createdDate, scanSubdirectories, disableThumbnails, allFiles,
            showHiddenFiles, showSubfoldersAsItems, displayOrder, rememberFileList, accessPin
        ) VALUES (
            $id, 'r$id', '/r$id', 'LOCAL', 15, 'NAME_ASC', 'LIST', 0, 0,
            0, 1, 10, 0, -1, 0,
            1, 0, 1, 1, 0, 0, 0,
            0, 0, 0, 0, $pin
        )
        """.trimIndent()

    private companion object {
        const val TEST_DB = "migration-test-64-to-65"
        const val PIN = "0420"
    }
}
