package com.sza.fastmediasorter.data.remote.exchange

import android.content.SharedPreferences
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.sza.core.exchange.InMemoryEntryStore
import com.sza.core.exchange.InMemorySecretStore
import com.sza.core.exchange.circle.CircleCrypto
import com.sza.core.exchange.circle.CircleIdentity
import com.sza.core.exchange.circle.CircleMembershipState
import com.sza.core.exchange.circle.CircleMode
import com.sza.core.exchange.circle.CircleStep
import com.sza.core.exchange.directory.DeviceExchangeCircleRecord
import com.sza.core.exchange.e2e.E2eBytes
import com.sza.core.exchange.security.KeyCipher
import com.sza.fastmediasorter.data.migration.LegacyExchangeStartupMigration
import com.sza.fastmediasorter.data.remote.sftp.anywhere.SftpRendezvousCodec
import com.sza.fastmediasorter.data.repository.settings.BackupSettingsKeys
import com.sza.fastmediasorter.data.repository.settings.KeystoreDeviceExchangeCircleStore
import com.sza.fastmediasorter.data.repository.settings.RawPreferencesStore
import com.sza.fastmediasorter.data.security.e2e.E2eDeviceKey
import com.sza.fastmediasorter.domain.exchange.StandardSettingsSerializer
import com.sza.fastmediasorter.domain.model.CircleServerSupport
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.ExchangeGrant
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.GeneralSecurityException

/**
 * Verifies Keystore-backed circle persistence, backup/export exclusions, idempotent startup migration keeping
 * [CircleMode.STRICT], P22 server-needs-update negotiation, and one-act removal ordering (`revoke` before
 * `circle-box-put`).
 */
class CircleStoreAndMigrationTest {

    @Test
    fun `keystore circle store round-trips encrypted state without plaintext secret or raw deviceId`() = runTest {
        val prefs = InMemorySharedPreferences()
        val store = KeystoreDeviceExchangeCircleStore(prefs, XorTestCipher(), Dispatchers.Unconfined)
        val secretBytes = ByteArray(CircleCrypto.SECRET_LENGTH) { (it + SECRET_SEED).toByte() }
        val secretB64 = E2eBytes.b64url(secretBytes)
        val prevSecretBytes = ByteArray(CircleCrypto.SECRET_LENGTH) { (it + PREV_SECRET_SEED).toByte() }
        val prevSecretB64 = E2eBytes.b64url(prevSecretBytes)
        val circleId = E2eBytes.b64url(ByteArray(CircleCrypto.CIRCLE_ID_LENGTH) { (it + 1).toByte() })
        val boxHash = ByteArray(CircleCrypto.SECRET_LENGTH) { (it + HASH_SEED).toByte() }
        val prevBoxHash = ByteArray(CircleCrypto.SECRET_LENGTH) { (it + PREV_HASH_SEED).toByte() }
        val deviceId = "device-secret-id-123456"
        val peerKem = E2eDeviceKey.generate().kem

        val original = CircleMembershipState.restore(
            mode = CircleMode.PERSONAL,
            identity = CircleIdentity(circleId, secretBytes, EPOCH_TWO, boxHash),
            trusted = mapOf("peer-1" to peerKem),
            removedDeviceIds = setOf("removed-1"),
            epochRemovals = setOf("removed-1"),
            rejectedBoxIds = listOf("bad-box-1"),
            previousIdentity = CircleIdentity(circleId, prevSecretBytes, 1L, prevBoxHash),
        )

        assertTrue(store.save(deviceId, original))
        // Neither raw deviceId nor clear circleSecret appears anywhere in SharedPreferences keys or values.
        assertTrue(prefs.backingMap.keys.none { it.contains(deviceId) })
        assertTrue(prefs.backingMap.values.none { it.toString().contains(secretB64) })
        assertTrue(prefs.backingMap.values.none { it.toString().contains(prevSecretB64) })
        assertTrue(prefs.backingMap.values.none { it.toString().contains(circleId) })

        val restored = checkNotNull(store.existing(deviceId))
        assertEquals(CircleMode.PERSONAL, restored.mode)
        assertEquals(circleId, restored.identity?.circleId)
        assertEquals(EPOCH_TWO, restored.identity?.epoch)
        assertArrayEquals(secretBytes, restored.identity?.secret)
        assertArrayEquals(boxHash, restored.identity?.epochBoxHash)
        assertEquals(circleId, restored.previousIdentity?.circleId)
        assertEquals(1L, restored.previousIdentity?.epoch)
        assertArrayEquals(prevSecretBytes, restored.previousIdentity?.secret)
        assertArrayEquals(prevBoxHash, restored.previousIdentity?.epochBoxHash)
        assertEquals(mapOf("peer-1" to peerKem), restored.trusted)
        assertEquals(setOf("removed-1"), restored.removedDeviceIds)
        assertEquals(setOf("removed-1"), restored.epochRemovals)
        assertEquals(listOf("bad-box-1"), restored.rejectedBoxIds)

        store.forget(deviceId)
        assertNull(store.existing(deviceId))
        assertEquals(CircleMode.STRICT, store.state(deviceId).mode)
    }

    @Test
    fun `keystore circle store encrypts and round-trips known members across restart`() = runTest {
        val prefs = InMemorySharedPreferences()
        val cipher = XorTestCipher()
        val deviceId = "device-known-owner-1"
        val circleId = E2eBytes.b64url(ByteArray(CircleCrypto.CIRCLE_ID_LENGTH) { (it + 7).toByte() })
        val known = CircleKnownMembers(
            circleId = circleId,
            seeded = true,
            memberDeviceIds = setOf("peer-alpha-99", "peer-beta-42"),
        )
        val writer = KeystoreDeviceExchangeCircleStore(prefs, cipher, Dispatchers.Unconfined)
        assertTrue(writer.saveKnownMembers(deviceId, known))
        assertTrue(prefs.backingMap.keys.none { it.contains(deviceId) })
        assertTrue(prefs.backingMap.values.none { it.toString().contains(circleId) })
        assertTrue(prefs.backingMap.values.none { it.toString().contains("peer-alpha-99") })

        val reader = KeystoreDeviceExchangeCircleStore(prefs, cipher, Dispatchers.Unconfined)
        assertEquals(known, reader.knownMembers(deviceId))

        reader.clearKnownMembers(deviceId)
        assertNull(reader.knownMembers(deviceId))

        assertTrue(reader.saveKnownMembers(deviceId, known))
        reader.forget(deviceId)
        assertNull(reader.knownMembers(deviceId))
    }

    @Test
    fun `legacy circle json without previousIdentity decodes cleanly with null previousIdentity`() = runTest {
        val prefs = InMemorySharedPreferences()
        val cipher = XorTestCipher()
        val writer = KeystoreDeviceExchangeCircleStore(prefs, cipher, Dispatchers.Unconfined)
        val circleId = E2eBytes.b64url(ByteArray(CircleCrypto.CIRCLE_ID_LENGTH) { (it + 2).toByte() })
        val secretBytes = ByteArray(CircleCrypto.SECRET_LENGTH) { (it + SECRET_SEED).toByte() }
        val deviceId = "dev-legacy-v1"
        val initial = CircleMembershipState.strict().link(CircleIdentity(circleId, secretBytes, 1L), emptyMap())
        assertTrue(writer.save(deviceId, initial))
        val key = prefs.backingMap.keys.single()
        val legacyJson = JsonObject().apply {
            addProperty("v", 1)
            addProperty("mode", CircleMode.PERSONAL.name)
            addProperty("circleId", circleId)
            addProperty("circleSecret", E2eBytes.b64url(secretBytes))
            addProperty("epoch", 1L)
            add("trusted", JsonObject())
            add("removedDeviceIds", JsonArray())
            add("epochRemovals", JsonArray())
            add("rejectedBoxIds", JsonArray())
        }.toString()
        val sealed = cipher.encrypt(legacyJson.toByteArray(Charsets.UTF_8))
        val encoded = E2eBytes.b64url(sealed.iv) + ":" + E2eBytes.b64url(sealed.ciphertext)
        prefs.edit().putString(key, encoded).commit()

        val restored = checkNotNull(writer.existing(deviceId))
        assertEquals(CircleMode.PERSONAL, restored.mode)
        assertEquals(1L, restored.identity?.epoch)
        assertNull(restored.previousIdentity)
    }

    @Test
    fun `processSecretBoxes refreshes directory inline and adopts rotation in one call`() = runTest {
        val selfKey = E2eDeviceKey.generate()
        val thirdKey = E2eDeviceKey.generate()
        val targetXKey = E2eDeviceKey.generate()
        val targetYKey = E2eDeviceKey.generate()
        val entry = DeviceExchangeAccountEntry(
            host = "exchange.example.org",
            port = SERVER_PORT,
            login = "alice",
            deviceId = "dev-self-a",
            pinnedCertificate = null,
            publicEndpoint = "exchange.example.org:8443",
            features = listOf(DeviceExchangeAccountEntry.FEATURE_SEALED, DeviceExchangeAccountEntry.FEATURE_CIRCLE),
            accountKind = DeviceExchangeAccountEntry.ACCOUNT_KIND_MEMBER,
        )
        val prefs = InMemorySharedPreferences()
        val cipher = XorTestCipher()
        val store = KeystoreDeviceExchangeCircleStore(prefs, cipher, Dispatchers.Unconfined)
        val transport = object : CircleWireTransport {
            override suspend fun send(entry: DeviceExchangeAccountEntry, envelope: DeviceExchangeEnvelope) = Unit
        }
        val keyStore = object : DeviceExchangeE2eKeyStore {
            override suspend fun keyFor(deviceId: String) = selfKey
            override suspend fun existing(deviceId: String) = selfKey
            override suspend fun forget(deviceId: String) = Unit
        }
        val manager = CircleMembershipManager(store, keyStore, transport)
        val scope = manager.serverScope(entry)
        val epoch1 = checkNotNull(CircleMembershipState.bootstrap().identity)

        fun device(id: String, key: E2eDeviceKey) = SftpRendezvousDevice(
            deviceId = id,
            deviceName = id,
            product = SftpRendezvousDevice.PRODUCT_FMS_ANDROID,
            productVersion = null,
            platform = SftpRendezvousDevice.PLATFORM_ANDROID,
            roles = emptyList(),
            presence = SftpRendezvousDevice.PRESENCE_ONLINE,
            updatedAtMs = 1_000L,
            writtenAtMs = 1_000L,
            ttlSeconds = DEFAULT_TTL,
            capabilities = listOf(SftpRendezvousDevice.CAPABILITY_E2E_V1, SftpRendezvousDevice.CAPABILITY_CIRCLE_V1),
            e2eKem = key.kem,
            circle = CircleCrypto.record(epoch1, scope, id, key.toCoreDeviceKey().publicKey),
        )

        val selfDev = device(entry.deviceId, selfKey)
        val thirdDev = device("dev-third-c", thirdKey)
        val targetXDev = device("dev-target-x", targetXKey)
        val targetYDev = device("dev-target-y", targetYKey)
        val dir = listOf(selfDev, thirdDev, targetXDev, targetYDev)
        val coreDir = dir.map(CircleMembershipManager::toCoreDeviceRecord)

        // Sub-case 1: self has NOT pinned dev-third-c yet; passing directory adopts in one call.
        store.save(
            entry.deviceId,
            CircleMembershipState.strict().link(epoch1, mapOf("dev-target-x" to targetXKey.kem)),
        )
        val thirdSelf = com.sza.core.exchange.e2e.E2eSelf("dev-third-c", thirdKey.toCoreDeviceKey())
        val thirdBox = CircleMembershipState.strict()
            .link(epoch1, mapOf(entry.deviceId to selfKey.kem, "dev-target-x" to targetXKey.kem))
            .remove("dev-target-x", coreDir, scope, thirdSelf, "box-refresh-1", 2_000L)
            .filterIsInstance<CircleStep.Send>()
            .first { it.frame.type == DeviceExchangeEnvelope.TYPE_CIRCLE_BOX_PUT }
            .frame.members.getAsJsonObject(DeviceExchangeEnvelope.KEY_BOX)
        val refreshOutcome = manager.processSecretBoxes(
            entry = entry,
            boxes = listOf(CircleQueuedBox("box-refresh-1", "secret", "2", EPOCH_TWO, null, "dev-third-c", thirdBox)),
            nowMs = 2_000L,
            directory = listOf(thirdDev),
        )
        assertEquals(1, refreshOutcome.adoptedCount)
        assertTrue("dev-third-c" in refreshOutcome.state.trusted)
    }

    @Test
    fun `processSecretBoxes resolves equal-epoch tie-break after restart via previousIdentity`() = runTest {
        val selfKey = E2eDeviceKey.generate()
        val thirdKey = E2eDeviceKey.generate()
        val targetXKey = E2eDeviceKey.generate()
        val targetYKey = E2eDeviceKey.generate()
        val entry = DeviceExchangeAccountEntry(
            host = "exchange.example.org",
            port = SERVER_PORT,
            login = "alice",
            deviceId = "dev-self-a",
            pinnedCertificate = null,
            publicEndpoint = "exchange.example.org:8443",
            features = listOf(DeviceExchangeAccountEntry.FEATURE_SEALED, DeviceExchangeAccountEntry.FEATURE_CIRCLE),
            accountKind = DeviceExchangeAccountEntry.ACCOUNT_KIND_MEMBER,
        )
        val prefs = InMemorySharedPreferences()
        val cipher = XorTestCipher()
        val store = KeystoreDeviceExchangeCircleStore(prefs, cipher, Dispatchers.Unconfined)
        val transport = object : CircleWireTransport {
            override suspend fun send(entry: DeviceExchangeAccountEntry, envelope: DeviceExchangeEnvelope) = Unit
        }
        val keyStore = object : DeviceExchangeE2eKeyStore {
            override suspend fun keyFor(deviceId: String) = selfKey
            override suspend fun existing(deviceId: String) = selfKey
            override suspend fun forget(deviceId: String) = Unit
        }
        val manager = CircleMembershipManager(store, keyStore, transport)
        val scope = manager.serverScope(entry)
        val epoch1 = checkNotNull(CircleMembershipState.bootstrap().identity)

        fun device(id: String, key: E2eDeviceKey) = SftpRendezvousDevice(
            deviceId = id,
            deviceName = id,
            product = SftpRendezvousDevice.PRODUCT_FMS_ANDROID,
            productVersion = null,
            platform = SftpRendezvousDevice.PLATFORM_ANDROID,
            roles = emptyList(),
            presence = SftpRendezvousDevice.PRESENCE_ONLINE,
            updatedAtMs = 1_000L,
            writtenAtMs = 1_000L,
            ttlSeconds = DEFAULT_TTL,
            capabilities = listOf(SftpRendezvousDevice.CAPABILITY_E2E_V1, SftpRendezvousDevice.CAPABILITY_CIRCLE_V1),
            e2eKem = key.kem,
            circle = CircleCrypto.record(epoch1, scope, id, key.toCoreDeviceKey().publicKey),
        )

        val selfDev = device(entry.deviceId, selfKey)
        val thirdDev = device("dev-third-c", thirdKey)
        val targetXDev = device("dev-target-x", targetXKey)
        val targetYDev = device("dev-target-y", targetYKey)
        val coreDir = listOf(selfDev, thirdDev, targetXDev, targetYDev)
            .map(CircleMembershipManager::toCoreDeviceRecord)
        val thirdSelf = com.sza.core.exchange.e2e.E2eSelf("dev-third-c", thirdKey.toCoreDeviceKey())

        // Rotate 1 -> 2, reload from fresh store, resolve concurrent epoch-2 box via previousIdentity.
        store.save(
            entry.deviceId,
            CircleMembershipState.strict().link(
                epoch1,
                mapOf("dev-target-x" to targetXKey.kem, "dev-target-y" to targetYKey.kem),
            ),
        )
        manager.removeMember(entry, "dev-target-x", listOf(selfDev, targetXDev, targetYDev), nowMs = 3_000L)
        val reloadedStore = KeystoreDeviceExchangeCircleStore(prefs, cipher, Dispatchers.Unconfined)
        assertEquals(1L, reloadedStore.existing(entry.deviceId)?.previousIdentity?.epoch)
        val reloadedManager = CircleMembershipManager(reloadedStore, keyStore, transport)

        val concurrentBox = CircleMembershipState.strict()
            .link(epoch1, mapOf(entry.deviceId to selfKey.kem, "dev-target-y" to targetYKey.kem))
            .remove("dev-target-y", coreDir, scope, thirdSelf, "box-tie-2", 3_000L)
            .filterIsInstance<CircleStep.Send>()
            .first { it.frame.type == DeviceExchangeEnvelope.TYPE_CIRCLE_BOX_PUT }
            .frame.members.getAsJsonObject(DeviceExchangeEnvelope.KEY_BOX)
        val tieOutcome = reloadedManager.processSecretBoxes(
            entry = entry,
            boxes = listOf(CircleQueuedBox("box-tie-2", "secret", "2", EPOCH_TWO, null, "dev-third-c", concurrentBox)),
            nowMs = 3_000L,
            directory = emptyList(),
        )
        assertEquals(1, tieOutcome.adoptedCount + tieOutcome.keptCurrentCount)
        assertEquals(0, tieOutcome.rejectedCount)
    }

    @Test
    fun `keystore circle store fails closed to STRICT when decryption fails`() = runTest {
        val prefs = InMemorySharedPreferences()
        val failingCipher = object : KeyCipher {
            override fun encrypt(plaintext: ByteArray): KeyCipher.CipherResult =
                KeyCipher.CipherResult(plaintext.copyOf(), ByteArray(IV_LENGTH))

            override fun decrypt(ciphertext: ByteArray, iv: ByteArray): ByteArray =
                throw GeneralSecurityException("keystore wiped")
        }
        val store = KeystoreDeviceExchangeCircleStore(prefs, failingCipher, Dispatchers.Unconfined)
        val deviceId = "dev-fail-closed"
        val secret = ByteArray(CircleCrypto.SECRET_LENGTH) { 9 }
        val circleId = E2eBytes.b64url(ByteArray(CircleCrypto.CIRCLE_ID_LENGTH) { 3 })
        val personal = CircleMembershipState.strict().link(CircleIdentity(circleId, secret, 1L), emptyMap())

        assertTrue(store.save(deviceId, personal))
        assertNull(store.existing(deviceId))
        assertEquals(CircleMode.STRICT, store.state(deviceId).mode)
    }

    @Test
    fun `circle secrets are excluded from Android backup, raw preferences export, and settings standard`() {
        val rawPrefs = mutablePreferencesOf(
            stringPreferencesKey("device_exchange_circle_abcd1234") to "encrypted-circle-blob",
            stringPreferencesKey("device_exchange_token_abcd1234") to "encrypted-token",
            stringPreferencesKey("color_theme") to "dark",
        )
        val exported = RawPreferencesStore.export(rawPrefs).map { it.key }
        assertFalse(exported.contains("device_exchange_circle_abcd1234"))
        assertFalse(BackupSettingsKeys.isAllowed("device_exchange_circle_abcd1234"))
        assertTrue(StandardSettingsSerializer.isMandatoryExcluded("device_exchange_circle_abcd1234"))
        assertTrue(StandardSettingsSerializer.isMandatoryExcluded("circleSecret"))
        assertTrue(StandardSettingsSerializer.isMandatoryExcluded("linkSecret"))

        val backupRules = File("src/main/res/xml/backup_rules.xml").readText()
        val extractionRules = File("src/main/res/xml/data_extraction_rules.xml").readText()
        listOf(
            KeystoreDeviceExchangeCircleStore.PREFS_NAME + ".xml",
            LegacyExchangeStartupMigration.CORE_TOKENS_PREFS + ".xml",
            LegacyExchangeStartupMigration.CORE_ENTRIES_PREFS + ".xml",
        ).forEach { prefFile ->
            assertTrue("backup_rules.xml missing $prefFile", backupRules.contains(prefFile))
            assertEquals(
                "data_extraction_rules.xml must exclude $prefFile in both cloud-backup and device-transfer",
                BOTH_SECTIONS,
                Regex(Regex.escape(prefFile)).findAll(extractionRules).count(),
            )
        }
    }

    @Test
    fun `startup migration is idempotent, preserves keys and tokens, and keeps STRICT without overwriting PERSONAL`() =
        runTest {
            val ownKey = E2eDeviceKey.generate()
            val peerKem = E2eDeviceKey.generate().kem
            val legacyEntry = DeviceExchangeAccountEntry(
                host = "exchange.example.org",
                port = SERVER_PORT,
                login = "alice",
                deviceId = "dev-existing-1",
                pinnedCertificate = "SHA256:leaf",
                features = listOf("sealed", "circle"),
                accountKind = DeviceExchangeAccountEntry.ACCOUNT_KIND_MEMBER,
            )
            val entryStore = InMemoryEntryStore()
            val secretStore = InMemorySecretStore()
            val circleStore = KeystoreDeviceExchangeCircleStore(
                InMemorySharedPreferences(),
                XorTestCipher(),
                Dispatchers.Unconfined,
            )
            val sentinelPrefs = InMemorySharedPreferences()
            val migration = LegacyExchangeStartupMigration(
                sentinelPrefs = sentinelPrefs,
                circleStore = circleStore,
                migratorProvider = {
                    LegacyFmsExchangeMigrator(
                        source = object : LegacyFmsExchangeSource {
                            override suspend fun accounts() = listOf(legacyEntry)
                            override suspend fun token(entry: DeviceExchangeAccountEntry) = "tok-preserved"
                            override suspend fun existingE2eKey(deviceId: String) = ownKey
                            override suspend fun trustedPeerKeys(ownDeviceId: String) = mapOf("peer-a" to peerKem)
                            override suspend fun grantSenderKeys(ownDeviceId: String) = emptyMap<String, String>()
                            override suspend fun strictGrants() = emptyList<ExchangeGrant>()
                            override suspend fun grantPassword(login: String): String? = null
                            override suspend fun broadcastGuests(sourceKey: String) = emptyList<String>()
                        },
                        targetEntryStore = entryStore,
                        targetSecretStore = secretStore,
                    )
                },
            )

            val firstRun = checkNotNull(migration.runIfNeeded())
            assertTrue(firstRun.allStrictMode)
            assertEquals(1, entryStore.getAccountEntries().size)
            assertEquals("tok-preserved", secretStore.token(firstRun.accounts.single().deviceEntry))
            val storedStrict = checkNotNull(circleStore.existing("dev-existing-1"))
            assertEquals(CircleMode.STRICT, storedStrict.mode)
            assertNull(storedStrict.identity)
            assertEquals(mapOf("peer-a" to peerKem), storedStrict.trusted)

            // Second runIfNeeded is a no-op via sentinel.
            assertNull(migration.runIfNeeded())

            // Even if user links PERSONAL and runMigration executes again, PERSONAL state is never overwritten.
            val personal = CircleMembershipState.bootstrap()
            assertTrue(circleStore.save("dev-existing-1", personal))
            migration.runMigration()
            assertEquals(CircleMode.PERSONAL, circleStore.state("dev-existing-1").mode)
            assertEquals(personal.identity?.circleId, circleStore.state("dev-existing-1").identity?.circleId)
        }

    @Test
    fun `negotiates circle + sealed features and surfaces P22 server-needs-update silently`() {
        val base = DeviceExchangeAccountEntry(
            host = "exchange.example.org",
            port = SERVER_PORT,
            login = "alice",
            deviceId = "dev-1",
            pinnedCertificate = null,
            accountKind = DeviceExchangeAccountEntry.ACCOUNT_KIND_MEMBER,
        )
        assertEquals(CircleServerSupport.UNKNOWN, base.circleServerSupport)
        assertFalse(base.takesPartInCircle)
        assertFalse(base.circleServerNeedsUpdate)

        val sealedOnly = base.copy(features = listOf(DeviceExchangeAccountEntry.FEATURE_SEALED))
        assertEquals(CircleServerSupport.SERVER_NEEDS_UPDATE, sealedOnly.circleServerSupport)
        assertTrue(sealedOnly.circleServerNeedsUpdate)
        assertFalse(sealedOnly.takesPartInCircle)

        val circleOnly = base.copy(features = listOf(DeviceExchangeAccountEntry.FEATURE_CIRCLE))
        assertEquals(CircleServerSupport.SERVER_NEEDS_UPDATE, circleOnly.circleServerSupport)
        assertFalse(circleOnly.takesPartInCircle)

        val supported = base.copy(
            features = listOf(DeviceExchangeAccountEntry.FEATURE_SEALED, DeviceExchangeAccountEntry.FEATURE_CIRCLE),
        )
        assertEquals(CircleServerSupport.SUPPORTED, supported.circleServerSupport)
        assertTrue(supported.takesPartInCircle)
        assertFalse(supported.circleServerNeedsUpdate)

        val guest = supported.copy(accountKind = DeviceExchangeAccountEntry.ACCOUNT_KIND_GUEST)
        assertEquals(CircleServerSupport.GUEST_NOT_PERMITTED, guest.circleServerSupport)
        assertFalse(guest.takesPartInCircle)
    }

    @Test
    fun `removeMember sends revoke before circle-box-put and codec preserves circle member bounds`() = runTest {
        val selfKey = E2eDeviceKey.generate()
        val peerBKey = E2eDeviceKey.generate()
        val peerCKey = E2eDeviceKey.generate()
        val entry = DeviceExchangeAccountEntry(
            host = "exchange.example.org",
            port = SERVER_PORT,
            login = "alice",
            deviceId = "dev-self-a",
            pinnedCertificate = null,
            publicEndpoint = "exchange.example.org:8443",
            features = listOf(DeviceExchangeAccountEntry.FEATURE_SEALED, DeviceExchangeAccountEntry.FEATURE_CIRCLE),
            accountKind = DeviceExchangeAccountEntry.ACCOUNT_KIND_MEMBER,
        )
        val circleStore = KeystoreDeviceExchangeCircleStore(
            InMemorySharedPreferences(),
            XorTestCipher(),
            Dispatchers.Unconfined,
        )
        val initial = CircleMembershipState.bootstrap()
        val identity = checkNotNull(initial.identity)
        val transport = object : CircleWireTransport {
            val types = mutableListOf<String>()
            override suspend fun send(entry: DeviceExchangeAccountEntry, envelope: DeviceExchangeEnvelope) {
                types += envelope.type
            }
        }
        val manager = CircleMembershipManager(
            circleStore = circleStore,
            e2eKeyStore = object : DeviceExchangeE2eKeyStore {
                override suspend fun keyFor(deviceId: String) = selfKey
                override suspend fun existing(deviceId: String) = selfKey
                override suspend fun forget(deviceId: String) = Unit
            },
            transport = transport,
        )
        val scope = manager.serverScope(entry)
        val linked = initial.link(identity, mapOf("dev-peer-b" to peerBKey.kem, "dev-peer-c" to peerCKey.kem))
        circleStore.save(entry.deviceId, linked)

        fun peerDevice(id: String, key: E2eDeviceKey) = SftpRendezvousDevice(
            deviceId = id,
            deviceName = id,
            product = SftpRendezvousDevice.PRODUCT_FMS_ANDROID,
            productVersion = null,
            platform = SftpRendezvousDevice.PLATFORM_ANDROID,
            roles = emptyList(),
            presence = SftpRendezvousDevice.PRESENCE_ONLINE,
            updatedAtMs = 1_000L,
            writtenAtMs = 1_000L,
            ttlSeconds = DEFAULT_TTL,
            capabilities = listOf(SftpRendezvousDevice.CAPABILITY_E2E_V1, SftpRendezvousDevice.CAPABILITY_CIRCLE_V1),
            e2eKem = key.kem,
            circle = CircleCrypto.record(identity, scope, id, key.toCoreDeviceKey().publicKey),
        )
        val peerB = peerDevice("dev-peer-b", peerBKey)
        val peerC = peerDevice("dev-peer-c", peerCKey)

        // Verify SftpRendezvousCodec round-trips the circle member within 256 bytes.
        val encodedPeer = SftpRendezvousCodec.encode(peerB)
        val decodedPeer = SftpRendezvousCodec.decode(encodedPeer) as SftpRendezvousDevice
        assertEquals(peerB.circle, decodedPeer.circle)
        assertTrue(
            SftpRendezvousCodec.circleBody(checkNotNull(peerB.circle)).toString().toByteArray(Charsets.UTF_8).size <=
                DeviceExchangeCircleRecord.MAX_JSON_BYTES,
        )

        val rotated = manager.removeMember(entry, "dev-peer-b", listOf(peerB, peerC), nowMs = 2_000L)
        assertEquals(EPOCH_TWO, rotated.identity?.epoch)
        assertTrue("dev-peer-b" in rotated.removedDeviceIds)
        assertEquals(
            listOf(
                DeviceExchangeEnvelope.TYPE_REVOKE,
                DeviceExchangeEnvelope.TYPE_CIRCLE_BOX_PUT,
                DeviceExchangeEnvelope.TYPE_CIRCLE_RECORD_PUT,
            ),
            transport.types,
        )
    }

    private class XorTestCipher : KeyCipher {
        override fun encrypt(plaintext: ByteArray): KeyCipher.CipherResult {
            val iv = ByteArray(IV_LENGTH) { (it + 1).toByte() }
            val ct = ByteArray(plaintext.size) { i -> (plaintext[i].toInt() xor MASK).toByte() }
            return KeyCipher.CipherResult(ct, iv)
        }

        override fun decrypt(ciphertext: ByteArray, iv: ByteArray): ByteArray =
            ByteArray(ciphertext.size) { i -> (ciphertext[i].toInt() xor MASK).toByte() }

        private companion object {
            const val MASK = 0x5A
        }
    }

    private class InMemorySharedPreferences : SharedPreferences {
        val backingMap = LinkedHashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(backingMap)
        override fun getString(key: String?, defValue: String?): String? = backingMap[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = backingMap[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = backingMap[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = backingMap[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = backingMap[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = backingMap.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private val removed = LinkedHashSet<String>()
            private var cleared = false

            override fun putString(key: String?, value: String?) = apply {
                if (key != null) pending[key] = value
            }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = this
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) removed += key }
            override fun clear() = apply { cleared = true }
            override fun commit(): Boolean {
                if (cleared) backingMap.clear()
                removed.forEach(backingMap::remove)
                backingMap.putAll(pending)
                return true
            }
            override fun apply() {
                commit()
            }
        }
    }

    private companion object {
        const val SERVER_PORT = 8443
        const val DEFAULT_TTL = 60L
        const val EPOCH_TWO = 2L
        const val SECRET_SEED = 17
        const val PREV_SECRET_SEED = 29
        const val HASH_SEED = 41
        const val PREV_HASH_SEED = 53
        const val IV_LENGTH = 12
        const val BOTH_SECTIONS = 2
    }
}
