package com.sza.fastmediasorter.data.local.db

import com.sza.fastmediasorter.testing.InMemoryRoomRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * S5115: proves the SQL of [MIGRATION_64_65] on the JVM. [AppDatabaseMigration64To65Test] validates the resulting
 * schema; here `resources` is replaced by the only columns the hop reads and the migration is run over it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Migration64To65SqlTest {

    @get:Rule
    val dbRule = InMemoryRoomRule { RuntimeEnvironment.getApplication() }

    private val db get() = dbRule.db.openHelper.writableDatabase

    @Test
    fun `only a row that carries a PIN is marked protected`() {
        db.execSQL("DROP TABLE `resources`")
        db.execSQL("CREATE TABLE `resources` (`id` INTEGER PRIMARY KEY NOT NULL, `accessPin` TEXT)")
        db.execSQL("INSERT INTO `resources` (`id`, `accessPin`) VALUES (1, '0420'), (2, NULL), (3, ''), (4, '  ')")

        MIGRATION_64_65.migrate(db)

        val marked = mutableListOf<Long>()
        db.query("SELECT `id` FROM `resources` WHERE `pin_required` = 1").use { cursor ->
            while (cursor.moveToNext()) marked += cursor.getLong(0)
        }
        assertEquals(listOf(1L), marked)
    }
}
