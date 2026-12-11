package com.sza.fastmediasorter.data.local.db

import com.sza.fastmediasorter.testing.InMemoryRoomRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * S5508: proves the SQL of [MIGRATION_65_66] on the JVM. [AppDatabaseMigration65To66Test] validates
 * the resulting schema against Room's exported JSON.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Migration65To66SqlTest {

    @get:Rule
    val dbRule = InMemoryRoomRule { RuntimeEnvironment.getApplication() }

    private val db get() = dbRule.db.openHelper.writableDatabase

    @Test
    fun `creates stream_hidden_channels empty and backfills lastPlayedAt`() {
        db.execSQL("DROP TABLE IF EXISTS `stream_hidden_channels`")
        db.execSQL("DROP TABLE `stream_user_state`")
        db.execSQL("DROP TABLE `stream_sources`")
        db.execSQL(
            "CREATE TABLE `stream_sources` (`id` TEXT PRIMARY KEY NOT NULL, `identityKey` TEXT NOT NULL, " +
                "`lastPlayedAt` INTEGER)"
        )
        db.execSQL(
            "CREATE TABLE `stream_user_state` (`identityKey` TEXT PRIMARY KEY NOT NULL, `pinned` INTEGER NOT NULL, " +
                "`sortIndex` INTEGER NOT NULL, `playOutcome` TEXT, `outcomeAt` INTEGER, `updatedAt` INTEGER NOT NULL)"
        )
        db.execSQL(
            "INSERT INTO `stream_sources` (`id`, `identityKey`, `lastPlayedAt`) " +
                "VALUES ('c1', '$IDENTITY_1', $PLAYED_AT)"
        )
        db.execSQL(
            "INSERT INTO `stream_user_state` (`identityKey`, `pinned`, `sortIndex`, `updatedAt`) " +
                "VALUES ('$IDENTITY_1', 1, 0, $PLAYED_AT), ('$IDENTITY_2', 0, 1, 100)"
        )

        MIGRATION_65_66.migrate(db)

        db.query("SELECT COUNT(*) FROM `stream_hidden_channels`").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(0, cursor.getInt(0))
        }
        db.query(
            "SELECT `lastPlayedAt` FROM `stream_user_state` WHERE `identityKey` = ?",
            arrayOf<Any>(IDENTITY_1),
        ).use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(PLAYED_AT, cursor.getLong(0))
        }
        db.query(
            "SELECT `lastPlayedAt` FROM `stream_user_state` WHERE `identityKey` = ?",
            arrayOf<Any>(IDENTITY_2),
        ).use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertTrue(cursor.isNull(0))
        }
    }

    private companion object {
        const val PLAYED_AT = 1_700_000_000_000L
        const val IDENTITY_1 = "web://radio.example/1"
        const val IDENTITY_2 = "web://radio.example/2"
    }
}
