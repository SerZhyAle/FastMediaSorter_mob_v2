package com.sza.fastmediasorter.data.repository.settings

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * S5117: every literal key of the shared settings store is declared either backed up or not, so a new
 * key cannot reach a backup, or silently miss one, without a decision.
 */
class BackupSettingsKeysTest {

    private val keyPattern = Regex("""(?:boolean|int|long|float|double|string|stringSet)PreferencesKey\("([^"$]+)"\)""")
    private val ownStoreMarkers = listOf("preferencesDataStore(", "PreferenceDataStoreFactory")

    private fun sharedStoreKeys(): Set<String> =
        File("src/main/java").walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .map { it.readText() }
            .filterNot { text -> ownStoreMarkers.any { text.contains(it) } }
            .flatMap { text -> keyPattern.findAll(text).map { it.groupValues[1] } }
            .toSet()

    @Test
    fun `every shared settings key is declared backed up or not`() {
        val keys = sharedStoreKeys()
        assertTrue("no keys found - wrong working directory?", keys.size > 100)

        val undeclared = keys.filterNot { key ->
            key in BackupSettingsKeys.ALLOWED ||
                key in BackupSettingsKeys.NOT_BACKED_UP ||
                BackupSettingsKeys.NOT_BACKED_UP_PREFIXES.any { key.startsWith(it) }
        }

        assertTrue("declare in BackupSettingsKeys: $undeclared", undeclared.isEmpty())
    }

    @Test
    fun `the two lists do not overlap`() {
        val both = BackupSettingsKeys.ALLOWED intersect BackupSettingsKeys.NOT_BACKED_UP
        assertTrue("listed twice: $both", both.isEmpty())
    }

    @Test
    fun `secrets are never allowed`() {
        listOf("default_password", "sftp_server_password_enc", "broadcast_link_password", "sftp_server_authorized_keys")
            .forEach { assertTrue(it, !BackupSettingsKeys.isAllowed(it)) }
    }
}
