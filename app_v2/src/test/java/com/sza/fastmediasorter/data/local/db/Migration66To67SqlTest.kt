package com.sza.fastmediasorter.data.local.db

import androidx.sqlite.db.SupportSQLiteDatabase
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

private const val EXPECTED_FROM_VERSION = 66
private const val EXPECTED_TO_VERSION = 67
private const val EXPECTED_SQL_COUNT = 3

class Migration66To67SqlTest {

    @Test
    fun `migration 66 to 67 creates auto_sort_rules table and indices`() {
        assertEquals(EXPECTED_FROM_VERSION, MIGRATION_66_67.startVersion)
        assertEquals(EXPECTED_TO_VERSION, MIGRATION_66_67.endVersion)

        val db = mockk<SupportSQLiteDatabase>(relaxed = true)
        val sqlStatements = mutableListOf<String>()
        val sqlSlot = slot<String>()

        MIGRATION_66_67.migrate(db)

        verify(exactly = EXPECTED_SQL_COUNT) { db.execSQL(capture(sqlSlot)) }
        sqlStatements.addAll(listOf(sqlSlot.captured))

        verify {
            db.execSQL(
                match { sql ->
                    sql.contains("CREATE TABLE IF NOT EXISTS `auto_sort_rules`") &&
                        sql.contains("`source_resource_id` INTEGER NOT NULL") &&
                        sql.contains("`target_resource_id` INTEGER NOT NULL") &&
                        sql.contains("`priority_order` INTEGER NOT NULL") &&
                        sql.contains("ON DELETE CASCADE")
                }
            )
        }
        verify {
            db.execSQL(
                match { sql ->
                    sql.contains("CREATE INDEX IF NOT EXISTS `index_auto_sort_rules_source_resource_id`")
                }
            )
        }
        verify {
            db.execSQL(
                match { sql ->
                    sql.contains("CREATE INDEX IF NOT EXISTS `index_auto_sort_rules_target_resource_id`")
                }
            )
        }
        assertTrue(sqlStatements.isNotEmpty())
    }
}
