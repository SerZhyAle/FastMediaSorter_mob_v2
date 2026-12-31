package com.sza.fastmediasorter.data.local.db

import android.database.sqlite.SQLiteConstraintException
import com.sza.fastmediasorter.testing.InMemoryRoomRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * FMSAND-6107: proves the SQL and dedup logic of [MIGRATION_68_69] on the JVM.
 * [AppDatabaseMigration68To69Test] validates the resulting Room schema.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Migration68To69SqlTest {

    @get:Rule
    val dbRule = InMemoryRoomRule { RuntimeEnvironment.getApplication() }

    private val db get() = dbRule.db.openHelper.writableDatabase

    @Test
    fun `deduplicates triple rows and two-account duplicates while preserving distinct PCs and locals`() {
        seedSchema()
        seedTripleStagingRows()
        seedTwoAccountWalkMediaRows()
        seedDistinctAndLocalRows()

        assertEquals(68, MIGRATION_68_69.startVersion)
        assertEquals(69, MIGRATION_68_69.endVersion)
        MIGRATION_68_69.migrate(db)

        assertEquals(listOf(2L, 4L, 6L, 7L, 8L), readSurvivingIds())
        assertWinnerPreservedAndMerged()
        assertFavoriteRepointed()
        assertDuplicateInsertRejected()
    }

    private fun seedSchema() {
        db.execSQL("DROP TABLE `resources`")
        db.execSQL(
            """
            CREATE TABLE `resources` (
                `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                `name` TEXT NOT NULL,
                `path` TEXT NOT NULL,
                `type` TEXT NOT NULL,
                `host_key_fingerprint` TEXT,
                `alt_access_paths` TEXT,
                `exchange_account` TEXT,
                `exchange_resource_id` TEXT,
                `exchange_device_name` TEXT,
                `lastBrowseDate` INTEGER,
                `lastViewedFile` TEXT,
                `isDestination` INTEGER NOT NULL DEFAULT 0,
                `isReadOnly` INTEGER NOT NULL DEFAULT 0,
                `accessPin` TEXT,
                `comment` TEXT,
                `showCommandPanel` INTEGER,
                `lastSyncDate` INTEGER,
                `fileCount` INTEGER NOT NULL DEFAULT 0,
                `lastAccessedDate` INTEGER NOT NULL DEFAULT 0,
                `displayOrder` INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL("DROP TABLE IF EXISTS `favorites`")
        db.execSQL(
            "CREATE TABLE `favorites` (`id` INTEGER PRIMARY KEY NOT NULL, `resourceId` INTEGER NOT NULL)"
        )
    }

    private fun seedTripleStagingRows() {
        db.execSQL(
            """
            INSERT INTO `resources` (
                id, name, path, type, host_key_fingerprint, alt_access_paths,
                exchange_account, exchange_resource_id, exchange_device_name, lastAccessedDate, displayOrder
            ) VALUES (
                1, 'C', 'sftp://10.0.0.1:2222/C', 'SFTP', '$FP_STAGING', '10.0.0.2:2222',
                'srv:7443/alice', 'res-staging-c', 'STAGING', 100, 0
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            INSERT INTO `resources` (
                id, name, path, type, host_key_fingerprint, alt_access_paths,
                exchange_account, exchange_resource_id, exchange_device_name,
                lastBrowseDate, lastViewedFile, isDestination, isReadOnly, lastAccessedDate, displayOrder
            ) VALUES (
                2, 'STAGING C Used', 'sftp://10.0.0.1:2222/C', 'SFTP', '$FP_STAGING', NULL,
                'srv:7443/alice', 'res-staging-c', 'STAGING',
                5000, '/C/photo.jpg', 1, 1, 200, 1
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            INSERT INTO `resources` (
                id, name, path, type, host_key_fingerprint, alt_access_paths,
                exchange_account, exchange_resource_id, exchange_device_name, lastAccessedDate, displayOrder
            ) VALUES (
                3, 'C', 'sftp://10.0.0.1:2222/C', 'SFTP', '$FP_STAGING', 'shareA@srv:7443',
                'srv:7443/alice', 'res-staging-c', 'STAGING', 150, 2
            )
            """.trimIndent()
        )
        db.execSQL("INSERT INTO `favorites` (`id`, `resourceId`) VALUES (10, 3)")
    }

    private fun seedTwoAccountWalkMediaRows() {
        db.execSQL(
            """
            INSERT INTO `resources` (
                id, name, path, type, host_key_fingerprint, alt_access_paths,
                exchange_account, exchange_resource_id, exchange_device_name, lastBrowseDate, displayOrder
            ) VALUES (
                4, 'walk-media', 'sftp://10.0.0.3:2222/walk-media', 'SFTP', '$FP_SZAMEDIA', '10.0.0.3:2222',
                'srv:7443/alice', 'res-walk-a', 'SZAMEDIA', 9000, 3
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            INSERT INTO `resources` (
                id, name, path, type, host_key_fingerprint, alt_access_paths,
                exchange_account, exchange_resource_id, exchange_device_name, lastAccessedDate, displayOrder
            ) VALUES (
                5, 'walk-media', 'sftp://10.0.0.3:2222/walk-media', 'SFTP', '$FP_SZAMEDIA', 'shareB@srv:7443',
                'srv:7443/bob', 'res-walk-b', 'SZAMEDIA', 100, 4
            )
            """.trimIndent()
        )
    }

    private fun seedDistinctAndLocalRows() {
        db.execSQL(
            """
            INSERT INTO `resources` (
                id, name, path, type, host_key_fingerprint,
                exchange_account, exchange_resource_id, exchange_device_name, displayOrder
            ) VALUES (
                6, 'C', 'sftp://10.0.0.4:2222/C', 'SFTP', '$FP_W25',
                'srv:7443/alice', 'res-w25-c', 'W25', 5
            )
            """.trimIndent()
        )
        db.execSQL(
            "INSERT INTO `resources` (id, name, path, type, displayOrder) " +
                "VALUES (7, 'DCIM', '/storage/emulated/0/DCIM', 'LOCAL', 6)"
        )
        db.execSQL(
            "INSERT INTO `resources` (id, name, path, type, displayOrder) " +
                "VALUES (8, 'Downloads', '/storage/emulated/0/Download', 'LOCAL', 7)"
        )
    }

    private fun readSurvivingIds(): List<Long> {
        val ids = mutableListOf<Long>()
        db.query("SELECT `id` FROM `resources` ORDER BY `id`").use { cursor ->
            while (cursor.moveToNext()) ids += cursor.getLong(0)
        }
        return ids
    }

    private fun assertWinnerPreservedAndMerged() {
        db.query(
            "SELECT `name`, `isReadOnly`, `isDestination`, `alt_access_paths` FROM `resources` WHERE `id` = 2"
        ).use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals("STAGING C Used", cursor.getString(0))
            assertEquals(1, cursor.getInt(1))
            assertEquals(1, cursor.getInt(2))
            val alts = cursor.getString(3)
            assertTrue(alts.contains("10.0.0.2:2222"))
            assertTrue(alts.contains("shareA@srv:7443"))
        }
    }

    private fun assertFavoriteRepointed() {
        db.query("SELECT `resourceId` FROM `favorites` WHERE `id` = 10").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(2L, cursor.getLong(0))
        }
    }

    private fun assertDuplicateInsertRejected() {
        try {
            db.execSQL(
                """
                INSERT INTO `resources` (
                    id, name, path, type, exchange_account, exchange_resource_id
                ) VALUES (99, 'Dup', 'sftp://10.0.0.1:2222/C', 'SFTP', 'srv:7443/alice', 'res-staging-c')
                """.trimIndent()
            )
            fail("Expected SQLiteConstraintException for duplicate exchange binding")
        } catch (_: SQLiteConstraintException) {
            // Expected by unique index.
        }
    }

    private companion object {
        const val FP_STAGING = "SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU"
        const val FP_SZAMEDIA = "SHA256:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
        const val FP_W25 = "SHA256:BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB"
    }
}
