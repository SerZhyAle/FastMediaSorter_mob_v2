package com.sza.fastmediasorter.data.local.db

import com.sza.fastmediasorter.testing.InMemoryRoomRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * FMSAND-5755: proves the SQL of [MIGRATION_67_68] on the JVM. [AppDatabaseMigration67To68Test] validates the
 * resulting schema; here `resources` is replaced with the minimal pre-migration shape and the hop is run over it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Migration67To68SqlTest {

    @get:Rule
    val dbRule = InMemoryRoomRule { RuntimeEnvironment.getApplication() }

    private val db get() = dbRule.db.openHelper.writableDatabase

    @Test
    fun `adds nullable exchange_device_name column preserving existing rows`() {
        db.execSQL("DROP TABLE `resources`")
        db.execSQL(
            "CREATE TABLE `resources` (" +
                "`id` INTEGER PRIMARY KEY NOT NULL, " +
                "`name` TEXT NOT NULL, " +
                "`exchange_account` TEXT, " +
                "`exchange_resource_id` TEXT)"
        )
        db.execSQL(
            "INSERT INTO `resources` (`id`, `name`, `exchange_account`, `exchange_resource_id`) " +
                "VALUES (1, 'PHOTO', 'srv:8443/u', 'res-1')"
        )

        assertEquals(67, MIGRATION_67_68.startVersion)
        assertEquals(68, MIGRATION_67_68.endVersion)
        MIGRATION_67_68.migrate(db)

        db.query("SELECT `name`, `exchange_device_name` FROM `resources` WHERE `id` = 1").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals("PHOTO", cursor.getString(0))
            assertNull(cursor.getString(1))
        }

        db.execSQL("UPDATE `resources` SET `exchange_device_name` = 'SZAMEDIA' WHERE `id` = 1")
        db.query("SELECT `exchange_device_name` FROM `resources` WHERE `id` = 1").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals("SZAMEDIA", cursor.getString(0))
        }
    }
}
