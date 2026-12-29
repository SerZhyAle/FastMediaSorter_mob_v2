package com.sza.fastmediasorter.data.remote.exchange

import com.sza.core.exchange.InMemoryEntryStore
import com.sza.core.exchange.InMemorySecretStore
import com.sza.core.exchange.SecretStore
import com.sza.core.exchange.circle.CircleMode
import com.sza.fastmediasorter.data.security.e2e.E2eDeviceKey
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.ExchangeGrant
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.sza.core.exchange.DeviceExchangeAccountEntry as CoreDeviceExchangeAccountEntry

class LegacyFmsExchangeMigratorTest {

    @Test
    fun `migrates account key token trust and strict grants without widening mode`() = runTest {
        val ownKey = E2eDeviceKey.generate()
        val peerKey = E2eDeviceKey.generate().kem
        val senderKey = E2eDeviceKey.generate().kem
        val entry = DeviceExchangeAccountEntry(
            host = "Exchange.Example.org",
            port = 8443,
            login = "Alice",
            deviceId = "dev-phone-1",
            pinnedCertificate = LEAF_PIN,
            autoAttach = true,
            publicEndpoint = "public.example.org:8443",
            outgoing = true,
            pinCapable = true,
            features = listOf("sealed", "clipboard", "circle"),
            accountKind = "member",
            pinnedKey = KEY_PIN,
            syncNotes = true,
            serverVersion = "26.12.26.1200",
        )
        val guestGrant = ExchangeGrant(
            grantId = "grant-secret-1",
            kind = ExchangeGrant.Kind.GUEST,
            rootUri = "content://tree/photos",
            login = "g-12345678",
            guest = "bob",
            rootName = "Photos",
        )
        val linkGrant = ExchangeGrant(
            grantId = "grant-secret-2",
            kind = ExchangeGrant.Kind.LINK,
            rootUri = "content://tree/docs",
            login = "g-87654321",
            linkShareId = "share-secret-id",
            rootName = "Docs",
        )
        val legacySource = FakeLegacySource(
            accountList = listOf(entry),
            tokens = mapOf(entry.identity to SECRET_TOKEN),
            keys = mapOf(entry.deviceId to ownKey),
            trusted = mapOf(entry.deviceId to mapOf("peer-1" to peerKey)),
            grantSenders = mapOf(entry.deviceId to mapOf("grant-secret-1" to senderKey)),
            grants = listOf(guestGrant, linkGrant),
            grantPasswords = mapOf("g-12345678" to GRANT_PASSWORD, "g-87654321" to "link-pass-123"),
            broadcastGuests = mapOf("src-radio" to listOf("bob", "carol")),
        )
        val entryStore = InMemoryEntryStore()
        val secretStore = InMemorySecretStore()
        var nextId = 0
        var clock = 1_700_000_000_000L
        val migrator = LegacyFmsExchangeMigrator(
            source = legacySource,
            targetEntryStore = entryStore,
            targetSecretStore = secretStore,
            entryIdGenerator = { "entry-${++nextId}" },
            nowMs = { clock },
        )

        val first = migrator.migrate(broadcastSourceKeys = listOf("src-radio"))
        clock += 60_000L
        val second = migrator.migrate(broadcastSourceKeys = listOf("src-radio"))

        assertEquals(1, entryStore.getAccountEntries().size)
        val account = first.accounts.single()
        assertMigratedAccount(second, account, secretStore, ownKey.kem)
        assertStrictIsolationAndRedaction(first, account, migrator, peerKey, senderKey)

        val bridgedKeys = BridgedCoreE2eKeyStore(FakeLegacyKeyStore(mapOf(entry.deviceId to ownKey)))
        val coreKey = bridgedKeys.existing(entry.deviceId)
        assertArrayEquals(ownKey.exportPrivateForSecretStore(), coreKey?.exportPrivateForSecretStore())
        assertEquals(ownKey.kem, coreKey?.kem)
    }

    private suspend fun assertMigratedAccount(
        second: MigratedFmsExchangeState,
        account: MigratedFmsAccount,
        secretStore: InMemorySecretStore,
        ownKem: String,
    ) {
        assertEquals("entry-1", account.entry.entryId)
        assertEquals("entry-1", second.accounts.single().entry.entryId)
        assertEquals(1_700_000_000_000L, second.accounts.single().entry.createdAt)
        assertEquals("exchange.example.org", account.entry.host)
        assertEquals(8443, account.entry.port)
        assertEquals("alice", account.entry.login)
        assertEquals("dev-phone-1", account.entry.deviceId)
        assertEquals(LEAF_PIN, account.entry.pin)
        assertEquals(KEY_PIN, account.entry.pinnedPublicKey)
        assertEquals("public.example.org:8443", account.entry.publicEndpoint)
        assertEquals(listOf("sealed", "clipboard", "circle"), account.entry.features)
        assertEquals("member", account.entry.accountKind)
        assertEquals("26.12.26.1200", account.entry.serverVersion)
        assertTrue(account.autoAttach)
        assertTrue(account.outgoing)
        assertTrue(account.pinCapable)
        assertTrue(account.syncNotes)
        assertEquals(ExchangeMigrationItemStatus.MIGRATED, account.tokenStatus)
        assertEquals(ExchangeMigrationItemStatus.ALREADY_PRESENT, second.accounts.single().tokenStatus)
        assertEquals(SECRET_TOKEN, secretStore.token(account.deviceEntry))
        assertTrue(account.hasE2eKey)
        assertEquals(ownKem, account.e2eKem)
    }

    private suspend fun assertStrictIsolationAndRedaction(
        first: MigratedFmsExchangeState,
        account: MigratedFmsAccount,
        migrator: LegacyFmsExchangeMigrator,
        peerKey: String,
        senderKey: String,
    ) {
        val circleState = first.circleStatesByDeviceId.getValue("dev-phone-1")
        assertEquals(CircleMode.STRICT, circleState.mode)
        assertNull(circleState.identity)
        assertEquals(mapOf("peer-1" to peerKey), circleState.trusted)
        assertFalse(circleState.isMember("peer-1", peerKey))
        assertTrue(first.allStrictMode)
        assertEquals(mapOf("grant-secret-1" to senderKey), first.grantSendersByDeviceId["dev-phone-1"])

        assertEquals(2, first.strictGrants.size)
        assertTrue(first.strictGrants.all { it.hasPassword })
        assertEquals(GRANT_PASSWORD, migrator.strictGrantPassword("g-12345678"))
        assertEquals(mapOf("src-radio" to listOf("bob", "carol")), first.broadcastGuestsBySource)

        val printed = first.toString() + account.toString() + first.strictGrants.joinToString()
        assertFalse(printed.contains("Exchange.Example.org", ignoreCase = true))
        assertFalse(printed.contains("Alice", ignoreCase = true))
        assertFalse(printed.contains(SECRET_TOKEN))
        assertFalse(printed.contains(LEAF_PIN))
        assertFalse(printed.contains(KEY_PIN))
        assertFalse(printed.contains(GRANT_PASSWORD))
        assertFalse(printed.contains("grant-secret-1"))
        assertFalse(printed.contains("share-secret-id"))
    }

    @Test
    fun `handles ipv6 absent key and refused token save without generating a new key`() = runTest {
        val entry = DeviceExchangeAccountEntry(
            host = "::1",
            port = 9443,
            login = "guest-user",
            deviceId = "dev-ipv6",
            pinnedCertificate = null,
            accountKind = "guest",
        )
        val migrator = LegacyFmsExchangeMigrator(
            source = FakeLegacySource(
                accountList = listOf(entry),
                tokens = mapOf(entry.identity to SECRET_TOKEN),
                keys = emptyMap(),
                trusted = emptyMap(),
                grantSenders = emptyMap(),
                grants = emptyList(),
                grantPasswords = emptyMap(),
                broadcastGuests = emptyMap(),
            ),
            targetEntryStore = InMemoryEntryStore(),
            targetSecretStore = RefusingSecretStore(),
        )

        val state = migrator.migrate()
        val account = state.accounts.single()

        assertEquals("::1", account.entry.host)
        assertEquals(9443, account.entry.port)
        assertEquals(ExchangeMigrationItemStatus.SAVE_REFUSED, account.tokenStatus)
        assertFalse(account.hasE2eKey)
        assertNull(account.e2eKem)
        assertTrue(state.allStrictMode)
    }

    private class FakeLegacySource(
        private val accountList: List<DeviceExchangeAccountEntry>,
        private val tokens: Map<String, String>,
        private val keys: Map<String, E2eDeviceKey>,
        private val trusted: Map<String, Map<String, String>>,
        private val grantSenders: Map<String, Map<String, String>>,
        private val grants: List<ExchangeGrant>,
        private val grantPasswords: Map<String, String>,
        private val broadcastGuests: Map<String, List<String>>,
    ) : LegacyFmsExchangeSource {
        override suspend fun accounts(): List<DeviceExchangeAccountEntry> = accountList
        override suspend fun token(entry: DeviceExchangeAccountEntry): String? = tokens[entry.identity]
        override suspend fun existingE2eKey(deviceId: String): E2eDeviceKey? = keys[deviceId]
        override suspend fun trustedPeerKeys(ownDeviceId: String): Map<String, String> =
            trusted[ownDeviceId].orEmpty()
        override suspend fun grantSenderKeys(ownDeviceId: String): Map<String, String> =
            grantSenders[ownDeviceId].orEmpty()
        override suspend fun strictGrants(): List<ExchangeGrant> = grants
        override suspend fun grantPassword(login: String): String? = grantPasswords[login]
        override suspend fun broadcastGuests(sourceKey: String): List<String> =
            broadcastGuests[sourceKey].orEmpty()
    }

    private class FakeLegacyKeyStore(
        private val keys: Map<String, E2eDeviceKey>,
    ) : DeviceExchangeE2eKeyStore {
        override suspend fun keyFor(deviceId: String): E2eDeviceKey? = keys[deviceId]
        override suspend fun existing(deviceId: String): E2eDeviceKey? = keys[deviceId]
        override suspend fun forget(deviceId: String) = Unit
    }

    private class RefusingSecretStore : SecretStore {
        override suspend fun token(entry: CoreDeviceExchangeAccountEntry): String? = null
        override suspend fun save(entry: CoreDeviceExchangeAccountEntry, token: String): Boolean = false
        override suspend fun forget(entry: CoreDeviceExchangeAccountEntry) = Unit
    }

    private companion object {
        const val LEAF_PIN = "sha256:leaf-pin-value"
        const val KEY_PIN = "sha256:key-pin-value"
        const val SECRET_TOKEN = "tok-super-secret"
        const val GRANT_PASSWORD = "grant-password-secret"
    }
}
