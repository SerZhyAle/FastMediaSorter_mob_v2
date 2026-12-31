package com.sza.fastmediasorter.data.local.db

import android.database.sqlite.SQLiteConstraintException
import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * FMSAND-6107: validates schema 68 -> 69 migration deduplicating triple exchange rows,
 * preserving distinct computers' drives, and enforcing the unique binding index.
 */
@RunWith(AndroidJUnit4::class)
class AppDatabaseMigration68To69Test {

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
    )

    @Test
    fun migrate68To69_deduplicatesTripleRowsAndAddsUniqueIndex() {
        helper.createDatabase(TEST_DB, OLD_SCHEMA).use { old ->
            old.execSQL(insertResource(1, "C", "sftp://10.0.0.1:2222/C", FP_STAGING, "res-c", null, 0))
            old.execSQL(insertResource(2, "C Used", "sftp://10.0.0.1:2222/C", FP_STAGING, "res-c", 5000L, 1))
            old.execSQL(insertResource(3, "C", "sftp://10.0.0.1:2222/C", FP_STAGING, "res-c", null, 0))
            old.execSQL(insertResource(4, "C", "sftp://10.0.0.2:2222/C", FP_W25, "res-w25-c", null, 0))
        }

        val db = helper.runMigrationsAndValidate(TEST_DB, NEW_SCHEMA, true, MIGRATION_68_69)

        db.query("SELECT id, name, isReadOnly FROM resources ORDER BY id").use { cursor ->
            assertEquals("two distinct computers should remain", 2, cursor.count)
            assertTrue(cursor.moveToFirst())
            assertEquals(2L, cursor.getLong(0))
            assertEquals("C Used", cursor.getString(1))
            assertEquals(1, cursor.getInt(2))
            assertTrue(cursor.moveToNext())
            assertEquals(4L, cursor.getLong(0))
        }

        try {
            db.execSQL(insertResource(99, "C Dup", "sftp://10.0.0.1:2222/C", FP_STAGING, "res-c", null, 0))
            fail("Expected SQLiteConstraintException on duplicate exchange binding")
        } catch (_: SQLiteConstraintException) {
            // Expected.
        }
        db.close()
    }

    private fun insertResource(
        id: Int,
        name: String,
        path: String,
        fingerprint: String,
        exchangeResourceId: String,
        lastBrowseDate: Long?,
        isReadOnly: Int,
    ): String {
        val browseSql = lastBrowseDate?.toString() ?: "NULL"
        return """
            INSERT INTO resources (
                id, name, path, type, supportedMediaTypesFlags, sortMode, displayMode, lastScrollPosition,
                fileCount, subfolderCount, lastAccessedDate, slideshowInterval, isDestination, destinationOrder,
                destinationColor, isWritable, isReadOnly, isAvailable, createdDate, lastBrowseDate,
                scanSubdirectories, disableThumbnails, allFiles, showHiddenFiles, showSubfoldersAsItems,
                displayOrder, rememberFileList, host_key_fingerprint, exchange_account, exchange_resource_id
            ) VALUES (
                $id, '$name', '$path', 'SFTP', 15, 'NAME_ASC', 'LIST', 0,
                0, 0, 1, 10, 0, -1,
                0, 1, $isReadOnly, 1, 1, $browseSql,
                1, 0, 0, 0, 1,
                $id, 0, '$fingerprint', 'srv:7443/alice', '$exchangeResourceId'
            )
        """.trimIndent()
    }

    private companion object {
        const val TEST_DB = "migration-test-68-to-69"
        const val OLD_SCHEMA = 68
        const val NEW_SCHEMA = 69
        const val FP_STAGING = "SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU"
        const val FP_W25 = "SHA256:BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB"
    }
}
