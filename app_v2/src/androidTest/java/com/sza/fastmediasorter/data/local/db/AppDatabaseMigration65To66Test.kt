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
 * S5508, STREAM-BANK 2.17: validates schema 65 -> 66 adding `stream_hidden_channels` and
 * `stream_user_state.lastPlayedAt` (backfilled from `stream_sources`).
 */
@RunWith(AndroidJUnit4::class)
class AppDatabaseMigration65To66Test {

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
    )

    @Test
    fun migrate65To66_createsHiddenTableAndBackfillsLastPlayedAt() {
        helper.createDatabase(TEST_DB, OLD_SCHEMA).use { old ->
            old.execSQL(
                """
                INSERT INTO stream_sources (
                    id, url, title, mediaKind, sourceOrigin, sortIndex, pinned, addedAt, lastPlayedAt, identityKey
                ) VALUES (
                    'cat-1', 'https://radio.example/1', 'Radio 1', 'AUDIO', 'CATALOG', 0, 1, 1000, $PLAYED_AT,
                    '$IDENTITY_1'
                )
                """.trimIndent()
            )
            old.execSQL(
                "INSERT INTO stream_user_state (identityKey, pinned, sortIndex, playOutcome, outcomeAt, updatedAt) " +
                    "VALUES ('$IDENTITY_1', 1, 0, 'OK', $PLAYED_AT, $PLAYED_AT)"
            )
            old.execSQL(
                "INSERT INTO stream_user_state (identityKey, pinned, sortIndex, playOutcome, outcomeAt, updatedAt) " +
                    "VALUES ('$IDENTITY_2', 0, 1, 'FAIL', 500, 500)"
            )
        }

        val db = helper.runMigrationsAndValidate(TEST_DB, NEW_SCHEMA, true, MIGRATION_65_66)

        db.query("SELECT COUNT(*) FROM stream_hidden_channels").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals("pre-2.17 deletions must never read as hidden", 0, cursor.getInt(0))
        }
        db.query(
            "SELECT lastPlayedAt FROM stream_user_state WHERE identityKey = ?",
            arrayOf<Any>(IDENTITY_1),
        ).use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(PLAYED_AT, cursor.getLong(0))
        }
        db.query(
            "SELECT lastPlayedAt FROM stream_user_state WHERE identityKey = ?",
            arrayOf<Any>(IDENTITY_2),
        ).use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertTrue(cursor.isNull(0))
        }
        db.close()
    }

    private companion object {
        const val TEST_DB = "migration-test-65-to-66"
        const val OLD_SCHEMA = 65
        const val NEW_SCHEMA = 66
        const val PLAYED_AT = 1_700_000_000_000L
        const val IDENTITY_1 = "web://radio.example/1"
        const val IDENTITY_2 = "web://radio.example/2"
    }
}
