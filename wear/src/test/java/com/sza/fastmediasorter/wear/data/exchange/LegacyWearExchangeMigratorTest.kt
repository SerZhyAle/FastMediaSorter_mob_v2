package com.sza.fastmediasorter.wear.data.exchange

import com.sza.core.exchange.DeviceExchangeAccountEntry
import com.sza.core.exchange.InMemoryEntryStore
import com.sza.core.exchange.InMemorySecretStore
import com.sza.core.exchange.SecretStore
import com.sza.core.exchange.circle.CircleMode
import com.sza.fastmediasorter.data.security.e2e.E2eDeviceKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LegacyWearExchangeMigratorTest {

    @Test
    fun `migrates watch entries tokens keys and trust idempotently in strict mode`() = runTest {
        val watchKey = E2eDeviceKey.generate()
        val peerKem = E2eDeviceKey.generate().kem
        val entry = WearExchangeEntry(
            host = "Watch.Example.org",
            port = 8443,
            login = "WearUser",
            deviceId = "dev-watch-1",
            pinnedCertificate = LEAF_PIN,
            outgoing = true,
            features = listOf("sealed", "stream-marks", "circle"),
            accountKind = "member",
            pinnedKey = KEY_PIN,
            marksSync = true,
        )
        val legacyEntries = FakeWearEntryStore(
            entriesList = listOf(entry),
            tokens = mutableMapOf(entry.identity to SECRET_TOKEN),
        )
        val legacyE2e = FakeWearExchangeE2eStore().apply {
            keys[entry.deviceId] = watchKey
            trust[entry.deviceId] = mapOf("phone-1" to peerKem)
        }
        val targetEntries = InMemoryEntryStore()
        val targetSecrets = InMemorySecretStore()
        var nextId = 0
        var clock = 1_700_000_000_000L
        val migrator = LegacyWearExchangeMigrator(
            legacyEntryStore = legacyEntries,
            legacyE2eStore = legacyE2e,
            targetEntryStore = targetEntries,
            targetSecretStore = targetSecrets,
            entryIdGenerator = { "wear-entry-${++nextId}" },
            nowMs = { clock },
        )

        val first = migrator.migrate()
        clock += 30_000L
        val second = migrator.migrate()

        assertEquals(1, targetEntries.getAccountEntries().size)
        val account = first.accounts.single()
        assertEquals("wear-entry-1", account.entry.entryId)
        assertEquals("wear-entry-1", second.accounts.single().entry.entryId)
        assertEquals(1_700_000_000_000L, second.accounts.single().entry.createdAt)
        assertEquals("watch.example.org", account.entry.host)
        assertEquals(8443, account.entry.port)
        assertEquals("wearuser", account.entry.login)
        assertEquals("dev-watch-1", account.entry.deviceId)
        assertEquals(LEAF_PIN, account.entry.pin)
        assertEquals(KEY_PIN, account.entry.pinnedPublicKey)
        assertTrue(account.outgoing)
        assertTrue(account.marksSync)
        assertEquals(WearExchangeMigrationItemStatus.MIGRATED, account.tokenStatus)
        assertEquals(WearExchangeMigrationItemStatus.ALREADY_PRESENT, second.accounts.single().tokenStatus)
        assertEquals(SECRET_TOKEN, targetSecrets.token(account.deviceEntry))
        assertTrue(account.hasE2eKey)
        assertEquals(watchKey.kem, account.e2eKem)

        val coreKey = migrator.bridgedKeyStore.existing(entry.deviceId)
        assertArrayEquals(watchKey.exportPrivateForSecretStore(), coreKey?.exportPrivateForSecretStore())
        assertEquals(watchKey.kem, coreKey?.kem)

        val circleState = first.circleStatesByDeviceId.getValue(entry.deviceId)
        assertEquals(CircleMode.STRICT, circleState.mode)
        assertNull(circleState.identity)
        assertEquals(mapOf("phone-1" to peerKem), circleState.trusted)
        assertFalse(circleState.isMember("phone-1", peerKem))
        assertTrue(first.allStrictMode)

        val printed = first.toString() + account.toString()
        assertFalse(printed.contains("Watch.Example.org", ignoreCase = true))
        assertFalse(printed.contains("WearUser", ignoreCase = true))
        assertFalse(printed.contains(SECRET_TOKEN))
        assertFalse(printed.contains(LEAF_PIN))
        assertFalse(printed.contains(KEY_PIN))
    }

    @Test
    fun `does not generate key for pre-e2e entry and reports refused token save`() = runTest {
        val entry = WearExchangeEntry(
            host = "192.0.2.10",
            port = 8443,
            login = "oldwatch",
            deviceId = "dev-old",
            pinnedCertificate = null,
        )
        val legacyEntries = FakeWearEntryStore(
            entriesList = listOf(entry),
            tokens = mutableMapOf(entry.identity to SECRET_TOKEN),
        )
        val legacyE2e = FakeWearExchangeE2eStore()
        val migrator = LegacyWearExchangeMigrator(
            legacyEntryStore = legacyEntries,
            legacyE2eStore = legacyE2e,
            targetEntryStore = InMemoryEntryStore(),
            targetSecretStore = RefusingWearSecretStore(),
        )

        val state = migrator.migrate()
        val account = state.accounts.single()

        assertEquals(WearExchangeMigrationItemStatus.SAVE_REFUSED, account.tokenStatus)
        assertFalse(account.hasE2eKey)
        assertNull(legacyE2e.existing(entry.deviceId))
        assertTrue(state.allStrictMode)
    }

    private class FakeWearEntryStore(
        entriesList: List<WearExchangeEntry>,
        private val tokens: MutableMap<String, String>,
    ) : WearExchangeEntryStore {
        private val flow = MutableStateFlow(entriesList)
        override val entries: Flow<List<WearExchangeEntry>> = flow
        override suspend fun all(): List<WearExchangeEntry> = flow.value
        override suspend fun put(entry: WearExchangeEntry) {
            flow.value = flow.value.filterNot { it.identity == entry.identity } + entry
        }
        override suspend fun remove(identity: String) {
            flow.value = flow.value.filterNot { it.identity == identity }
        }
        override suspend fun setOutgoing(identity: String) {
            flow.value = flow.value.map { it.copy(outgoing = it.identity == identity) }
        }
        override suspend fun token(identity: String): String? = tokens[identity]
        override suspend fun saveToken(identity: String, token: String): Boolean {
            tokens[identity] = token
            return true
        }
        override suspend fun forgetToken(identity: String) {
            tokens.remove(identity)
        }
    }

    private class RefusingWearSecretStore : SecretStore {
        override suspend fun token(entry: DeviceExchangeAccountEntry): String? = null
        override suspend fun save(entry: DeviceExchangeAccountEntry, token: String): Boolean = false
        override suspend fun forget(entry: DeviceExchangeAccountEntry) = Unit
    }

    private companion object {
        const val LEAF_PIN = "sha256:wear-leaf"
        const val KEY_PIN = "sha256:wear-key"
        const val SECRET_TOKEN = "wear-secret-token"
    }
}
