package com.sza.fastmediasorter.wear.data.exchange

import android.content.SharedPreferences
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.sza.core.exchange.EntryStore
import com.sza.core.exchange.ExchangeAccountEntry
import com.sza.core.exchange.ExchangeAccountState
import com.sza.core.exchange.SecretStore
import com.sza.core.exchange.circle.CircleCrypto
import com.sza.core.exchange.circle.CircleIdentity
import com.sza.core.exchange.circle.CircleMembershipState
import com.sza.core.exchange.circle.CircleMode
import com.sza.core.exchange.circle.CircleStep
import com.sza.core.exchange.circle.SecretBoxResult
import com.sza.core.exchange.directory.DeviceExchangeDeviceRecord
import com.sza.core.exchange.directory.DeviceExchangeRecordCodec
import com.sza.core.exchange.e2e.E2eBytes
import com.sza.core.exchange.e2e.E2eDeviceKey
import com.sza.core.exchange.e2e.E2eSelf
import com.sza.core.exchange.security.KeyCipher
import com.sza.fastmediasorter.wear.data.wear.WearCircleAutoJoinRequest
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.GeneralSecurityException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import com.sza.core.exchange.DeviceExchangeAccountEntry as CoreDeviceExchangeAccountEntry

/**
 * FMSAND-6069: watch Keystore circle store, idempotent [LegacyWearExchangeStartupMigration] keeping STRICT,
 * auto-join coordinator, `circle-record-put`, and directory `circle` parsing.
 */
class WearExchangeCircleStoreAndMigrationTest {

    @Test
    fun `keystore circle store encrypts circleSecret, round-trips state, and fails closed on decrypt error`() =
        runTest {
            val prefs = InMemorySharedPreferences()
            val cipher = AesGcmTestCipher()
            val store = KeystoreWearExchangeCircleStore(prefs, cipher, Dispatchers.Unconfined)
            val secret = ByteArray(CircleCrypto.SECRET_LENGTH) { (it + 3).toByte() }
            val circleId = E2eBytes.b64url(ByteArray(CircleCrypto.CIRCLE_ID_LENGTH) { (it + 1).toByte() })
            val state = CircleMembershipState.strict().link(
                CircleIdentity(circleId, secret, epoch = 2L),
                mapOf("phone-1" to "kem-phone-1"),
            )

            assertTrue(store.save(WATCH_ID, state))
            // Stored ciphertext must never expose circleSecret or circleId in plaintext.
            val rawValues = prefs.all.values.joinToString("\n")
            assertFalse(rawValues.contains(E2eBytes.b64url(secret)))
            assertFalse(rawValues.contains(circleId))

            val restored = checkNotNull(store.existing(WATCH_ID))
            assertEquals(CircleMode.PERSONAL, restored.mode)
            assertEquals(circleId, restored.identity?.circleId)
            assertEquals(2L, restored.identity?.epoch)
            assertArrayEquals(secret, restored.identity?.secret)
            assertEquals(mapOf("phone-1" to "kem-phone-1"), restored.trusted)

            // Undecryptable ciphertext fails closed to null / STRICT.
            cipher.failDecrypt = true
            assertNull(store.existing(WATCH_ID))
            assertEquals(CircleMode.STRICT, store.state(WATCH_ID).mode)

            cipher.failDecrypt = false
            store.forget(WATCH_ID)
            assertNull(store.existing(WATCH_ID))
        }

    @Test
    fun `keystore circle store persists previousIdentity and resolves equal-epoch tie-break after reload`() =
        runTest {
            val prefs = InMemorySharedPreferences()
            val cipher = AesGcmTestCipher()
            val writer = KeystoreWearExchangeCircleStore(prefs, cipher, Dispatchers.Unconfined)
            val watchKey = E2eDeviceKey.generate()
            val removerKey = E2eDeviceKey.generate()
            val targetAKey = E2eDeviceKey.generate()
            val targetBKey = E2eDeviceKey.generate()
            val watchSelf = E2eSelf(WATCH_ID, watchKey)
            val removerSelf = E2eSelf(REMOVER_ID, removerKey)
            val scope = CircleCrypto.serverScope("ex.example:44022", "owner")
            val epoch1 = CircleIdentity(
                circleId = E2eBytes.b64url(ByteArray(CircleCrypto.CIRCLE_ID_LENGTH) { (it + 11).toByte() }),
                secret = ByteArray(CircleCrypto.SECRET_LENGTH) { (it + 21).toByte() },
                epoch = 1L,
            )

            val watchInitial = CircleMembershipState.strict().link(
                epoch1,
                mapOf(TARGET_A_ID to targetAKey.kem, TARGET_B_ID to targetBKey.kem),
            )
            val watchDir = listOf(
                circlePeerRecord(WATCH_ID, watchKey, epoch1, scope),
                circlePeerRecord(TARGET_A_ID, targetAKey, epoch1, scope),
                circlePeerRecord(TARGET_B_ID, targetBKey, epoch1, scope),
            )
            val watchRotated = watchInitial.remove(TARGET_A_ID, watchDir, scope, watchSelf, "box-w1", NOW_MS)
                .filterIsInstance<CircleStep.Commit>()
                .single()
                .state
            assertTrue(writer.save(WATCH_ID, watchRotated))

            val rawPrefs = prefs.all.values.joinToString("\n")
            assertFalse(rawPrefs.contains(E2eBytes.b64url(epoch1.secret)))
            assertFalse(rawPrefs.contains(E2eBytes.b64url(checkNotNull(watchRotated.identity).secret)))

            // Simulate process restart with a fresh store instance over the same preferences.
            val reloaded = KeystoreWearExchangeCircleStore(prefs, cipher, Dispatchers.Unconfined)
            val restored = checkNotNull(reloaded.existing(WATCH_ID))
            assertEquals(1L, restored.previousIdentity?.epoch)
            assertArrayEquals(epoch1.secret, restored.previousIdentity?.secret)

            // Unpinned remover concurrently rotates 1 -> 2 with prevProof signed under epoch 1.
            val removerInitial = CircleMembershipState.strict().link(
                epoch1,
                mapOf(WATCH_ID to watchKey.kem, TARGET_B_ID to targetBKey.kem),
            )
            val removerDir = listOf(
                circlePeerRecord(REMOVER_ID, removerKey, epoch1, scope),
                circlePeerRecord(WATCH_ID, watchKey, epoch1, scope),
                circlePeerRecord(TARGET_B_ID, targetBKey, epoch1, scope),
            )
            val removerBox = removerInitial.remove(TARGET_B_ID, removerDir, scope, removerSelf, "box-r1", NOW_MS)
                .filterIsInstance<CircleStep.Send>()
                .first { it.frame.type == "circle-box-put" }
                .frame.members.getAsJsonObject("box")

            val result = restored.receive("box-r1", 2L, removerBox, emptyList(), scope, watchSelf)
            assertTrue(
                "Expected Adopted or KeptCurrent, got ${result::class.simpleName}",
                result is SecretBoxResult.Adopted || result is SecretBoxResult.KeptCurrent,
            )

            // Legacy v1 JSON without previousIdentity must still decode with previousIdentity = null.
            val legacyJson = JsonObject().apply {
                addProperty("v", 1)
                addProperty("mode", CircleMode.PERSONAL.name)
                addProperty("circleId", epoch1.circleId)
                addProperty("circleSecret", E2eBytes.b64url(epoch1.secret))
                addProperty("epoch", 1L)
                add("trusted", JsonObject())
                add("removedDeviceIds", JsonArray())
                add("epochRemovals", JsonArray())
                add("rejectedBoxIds", JsonArray())
            }.toString()
            val sealed = cipher.encrypt(legacyJson.toByteArray(Charsets.UTF_8))
            val key = prefs.all.keys.single()
            val legacyPrefs = InMemorySharedPreferences()
            val encodedLegacy = E2eBytes.b64url(sealed.iv) + ":" + E2eBytes.b64url(sealed.ciphertext)
            legacyPrefs.edit().putString(key, encodedLegacy).commit()
            val legacyStore = KeystoreWearExchangeCircleStore(legacyPrefs, cipher, Dispatchers.Unconfined)
            val legacyRestored = checkNotNull(legacyStore.existing(WATCH_ID))
            assertEquals(CircleMode.PERSONAL, legacyRestored.mode)
            assertNull(legacyRestored.previousIdentity)
        }

    private fun circlePeerRecord(
        deviceId: String,
        key: E2eDeviceKey,
        identity: CircleIdentity,
        scope: ByteArray,
    ): DeviceExchangeDeviceRecord = DeviceExchangeDeviceRecord(
        deviceId = deviceId,
        deviceName = deviceId,
        product = "fms-android",
        productVersion = null,
        platform = "android",
        roles = emptyList(),
        presence = "online",
        updatedAtMs = NOW_MS,
        writtenAtMs = NOW_MS,
        ttlSeconds = 60L,
        receiver = null,
        offlineReason = null,
        capabilities = listOf(
            DeviceExchangeDeviceRecord.CAPABILITY_E2E_V1,
            DeviceExchangeDeviceRecord.CAPABILITY_CIRCLE_V1,
        ),
        e2eKem = key.kem,
        lastSeenMs = NOW_MS,
        circle = CircleCrypto.record(identity, scope, deviceId, key.publicKey),
    )

    @Test
    fun `startup migration is idempotent, keeps STRICT on existing installs, and preserves PERSONAL state`() =
        runTest {
            val existingEntry = WearExchangeEntry("ex.example", 44_022, "owner", WATCH_ID, null, outgoing = true)
            val entryStore = InMemoryWearEntryStore(listOf(existingEntry)).apply {
                saveToken(existingEntry.identity, "tok-1")
            }
            val e2eStore = FakeWearExchangeE2eStore().apply {
                keyFor(WATCH_ID)
                saveTrusted(WATCH_ID, mapOf("peer-1" to "peer-kem-1"))
            }
            val circleStore = KeystoreWearExchangeCircleStore(
                InMemorySharedPreferences(),
                AesGcmTestCipher(),
                Dispatchers.Unconfined,
            )
            val sentinelPrefs = InMemorySharedPreferences()
            val coreEntryStore = InMemoryCoreEntryStore()
            val coreSecretStore = InMemoryCoreSecretStore()

            val startup = LegacyWearExchangeStartupMigration(
                sentinelPrefs = sentinelPrefs,
                circleStore = circleStore,
                migratorProvider = {
                    LegacyWearExchangeMigrator(
                        legacyEntryStore = entryStore,
                        legacyE2eStore = e2eStore,
                        targetEntryStore = coreEntryStore,
                        targetSecretStore = coreSecretStore,
                    )
                },
            )

            val first = checkNotNull(startup.runIfNeeded())
            assertTrue(first.allStrictMode)
            assertEquals(CircleMode.STRICT, circleStore.state(WATCH_ID).mode)
            assertNull(circleStore.state(WATCH_ID).identity)
            // Second run is a no-op because sentinel is marked done.
            assertNull(startup.runIfNeeded())

            // Even if migration runs directly after the watch linked to PERSONAL, PERSONAL state is preserved.
            val linked = CircleMembershipState.strict().link(
                CircleIdentity(
                    E2eBytes.b64url(ByteArray(CircleCrypto.CIRCLE_ID_LENGTH) { 7 }),
                    ByteArray(CircleCrypto.SECRET_LENGTH) { 9 },
                    epoch = 1L,
                ),
                emptyMap(),
            )
            assertTrue(circleStore.save(WATCH_ID, linked))
            startup.runMigration()
            assertEquals(CircleMode.PERSONAL, circleStore.state(WATCH_ID).mode)
            assertEquals(linked.identity?.circleId, circleStore.state(WATCH_ID).identity?.circleId)
        }

    @Test
    fun `coordinator requests auto-join for STRICT member entries only and publishes circle-record-put when live`() =
        runTest {
            val memberEntry = WearExchangeEntry(
                host = "ex.example",
                port = 44_022,
                login = "owner",
                deviceId = WATCH_ID,
                pinnedCertificate = null,
                features = listOf(WearExchangeEntry.FEATURE_SEALED, WearExchangeEntry.FEATURE_CIRCLE),
            )
            val guestEntry = WearExchangeEntry(
                host = "guest.example",
                port = 44_022,
                login = "guest",
                deviceId = "GUESTDEVICEID000000001",
                pinnedCertificate = null,
                accountKind = WearExchangeEntry.ACCOUNT_KIND_GUEST,
            )
            val entryStore = InMemoryWearEntryStore(listOf(memberEntry, guestEntry))
            val e2eStore = FakeWearExchangeE2eStore().apply {
                keyFor(memberEntry.deviceId)
                keyFor(guestEntry.deviceId)
            }
            val circleStore = KeystoreWearExchangeCircleStore(
                InMemorySharedPreferences(),
                AesGcmTestCipher(),
                Dispatchers.Unconfined,
            )
            val sentRequests = mutableListOf<WearCircleAutoJoinRequest>()
            val sender = object : WearCircleAutoJoinSender {
                override suspend fun sendAutoJoinRequest(request: WearCircleAutoJoinRequest): Boolean {
                    sentRequests += request
                    return true
                }
            }
            val streams = mockk<WearExchangeControlStreams>(relaxed = true) {
                every { live } returns MutableStateFlow(emptyMap())
                coEvery { send(any(), any()) } returns true
            }
            val coordinator = WearExchangeCircleCoordinator(
                entryStore = entryStore,
                e2eStore = e2eStore,
                circleStore = circleStore,
                streams = streams,
                visibility = WearAppVisibility(),
                autoJoinSender = sender,
            )

            assertEquals(1, coordinator.requestAutoJoinForStrictEntries())
            assertEquals(1, sentRequests.size)
            assertEquals(memberEntry.deviceId, sentRequests.single().watchDeviceId)
            assertEquals(memberEntry.identity, sentRequests.single().entryIdentity)

            // Link watch to PERSONAL -> auto-join stops asking and circle-record-put publishes when live.
            val identity = CircleIdentity(
                circleId = E2eBytes.b64url(ByteArray(CircleCrypto.CIRCLE_ID_LENGTH) { 2 }),
                secret = ByteArray(CircleCrypto.SECRET_LENGTH) { 4 },
                epoch = 5L,
            )
            circleStore.save(memberEntry.deviceId, CircleMembershipState.strict().link(identity, emptyMap()))
            assertEquals(0, coordinator.requestAutoJoinForStrictEntries())

            val liveStream = WearExchangeLiveStream(
                identity = memberEntry.identity,
                generation = 1L,
                publicEndpoint = "ex.example:44022",
                welcome = WearExchangeWelcome(
                    publicEndpoint = "ex.example:44022",
                    keepaliveSeconds = 60,
                    features = listOf(WearExchangeEntry.FEATURE_SEALED, WearExchangeEntry.FEATURE_CIRCLE),
                    accountKind = "member",
                ),
            )
            val sentEnvelope = slot<WearExchangeEnvelope>()
            coEvery { streams.send(memberEntry.identity, capture(sentEnvelope)) } returns true

            assertTrue(coordinator.publishForStream(memberEntry, liveStream, force = false))
            assertEquals(WearExchangeEnvelope.TYPE_CIRCLE_RECORD_PUT, sentEnvelope.captured.type)
            val circleObj = checkNotNull(sentEnvelope.captured.obj(WearExchangeEnvelope.KEY_CIRCLE))
            assertEquals(identity.circleId, circleObj.get("id").asString)
            assertEquals(5L, circleObj.get("epoch").asLong)

            // Server without circle feature -> never sends circle-record-put (P22).
            val oldServerStream = liveStream.copy(
                generation = 2L,
                welcome = liveStream.welcome?.copy(features = listOf(WearExchangeEntry.FEATURE_SEALED)),
            )
            assertFalse(coordinator.publishForStream(memberEntry, oldServerStream, force = true))
            coVerify(exactly = 1) { streams.send(memberEntry.identity, any()) }
        }

    @Test
    fun `behind PERSONAL watch auto-sends auto-join request on higher-epoch directory peer`() = runTest {
        val memberEntry = WearExchangeEntry(
            host = "ex.example",
            port = 44022,
            login = "owner",
            deviceId = WATCH_ID,
            pinnedCertificate = null,
            features = listOf(WearExchangeEntry.FEATURE_SEALED, WearExchangeEntry.FEATURE_CIRCLE),
            accountKind = "member",
        )
        val entryStore = mockk<WearExchangeEntryStore> {
            coEvery { all() } returns listOf(memberEntry)
            every { entries } returns MutableStateFlow(listOf(memberEntry))
        }
        val e2eStore = FakeWearExchangeE2eStore().apply { keyFor(WATCH_ID) }
        val circleStore = KeystoreWearExchangeCircleStore(
            InMemorySharedPreferences(),
            AesGcmTestCipher(),
            Dispatchers.Unconfined,
        )
        val identity = CircleIdentity(
            circleId = E2eBytes.b64url(ByteArray(CircleCrypto.CIRCLE_ID_LENGTH) { 2 }),
            secret = ByteArray(CircleCrypto.SECRET_LENGTH) { 4 },
            epoch = 5L,
        )
        circleStore.save(memberEntry.deviceId, CircleMembershipState.strict().link(identity, emptyMap()))
        val sentRequests = mutableListOf<WearCircleAutoJoinRequest>()
        val sender = object : WearCircleAutoJoinSender {
            override suspend fun sendAutoJoinRequest(request: WearCircleAutoJoinRequest): Boolean {
                sentRequests += request
                return true
            }
        }
        val streams = mockk<WearExchangeControlStreams>(relaxed = true) {
            every { live } returns MutableStateFlow(emptyMap())
        }
        val coordinator = WearExchangeCircleCoordinator(
            entryStore = entryStore,
            e2eStore = e2eStore,
            circleStore = circleStore,
            streams = streams,
            visibility = WearAppVisibility(),
            autoJoinSender = sender,
        )
        val aheadDirJson = """
            {
              "revision": 2,
              "devices": [
                {
                  "deviceId": "AHEADPHONE00000000001",
                  "deviceName": "Phone",
                  "presence": "online",
                  "capabilities": ["e2e-v1", "circle-v1"],
                  "circle": { "v": 1, "id": "${identity.circleId}", "epoch": 6, "tag": "ahead-tag" }
                }
              ],
              "broadcasts": []
            }
        """.trimIndent()
        val dirEnvelope = WearExchangeEnvelope(
            WearExchangeEnvelope.TYPE_DIRECTORY,
            com.google.gson.JsonParser.parseString(aheadDirJson).asJsonObject,
        )
        coordinator.recordDirectorySnapshot(memberEntry.identity, WearExchangeDirectoryState.of(dirEnvelope))
        assertTrue(coordinator.triggerAutoJoinIfBehind(memberEntry.identity))
        assertEquals(1, sentRequests.size)
        assertEquals(memberEntry.deviceId, sentRequests.single().watchDeviceId)
    }

    @Test
    fun `directory state parses circle-v1 capability and circle record`() {
        val circleRecord = CircleCrypto.record(
            identity = CircleIdentity(
                E2eBytes.b64url(ByteArray(CircleCrypto.CIRCLE_ID_LENGTH) { 3 }),
                ByteArray(CircleCrypto.SECRET_LENGTH) { 5 },
                epoch = 2L,
            ),
            scope = CircleCrypto.serverScope("ex.example:44022", "owner"),
            deviceId = "phone-dev",
            kem = com.sza.core.exchange.e2e.E2eDeviceKey.generate().publicKey,
        )
        val deviceObj = JsonObject().apply {
            addProperty("deviceId", "phone-dev")
            addProperty("deviceName", "Phone")
            addProperty("product", "fms-android")
            addProperty("presence", "online")
            add(
                "capabilities",
                JsonArray().apply {
                    add("e2e-v1")
                    add("circle-v1")
                }
            )
            add("circle", DeviceExchangeRecordCodec.circleBody(circleRecord))
        }
        val directoryEnvelope = WearExchangeEnvelope.of(WearExchangeEnvelope.TYPE_DIRECTORY) {
            addProperty("revision", 1L)
            add("devices", JsonArray().apply { add(deviceObj) })
            add("broadcasts", JsonArray())
        }

        val state = WearExchangeDirectoryState.of(directoryEnvelope)
        val parsed = checkNotNull(state.devices["phone-dev"])
        assertTrue(parsed.sealsCapable)
        assertTrue(parsed.circleCapable)
        assertNotNull(parsed.circle)
        assertEquals(circleRecord.id, parsed.circle?.id)
        assertEquals(circleRecord.epoch, parsed.circle?.epoch)
        assertEquals(circleRecord.tag, parsed.circle?.tag)
    }

    private class AesGcmTestCipher : KeyCipher {
        private val key = SecretKeySpec(ByteArray(AES_KEY_BYTES) { (it + 1).toByte() }, "AES")
        var failDecrypt = false

        override fun encrypt(plaintext: ByteArray): KeyCipher.CipherResult {
            val iv = ByteArray(GCM_IV_BYTES) { (it + 7).toByte() }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            return KeyCipher.CipherResult(ciphertext = cipher.doFinal(plaintext), iv = iv)
        }

        override fun decrypt(ciphertext: ByteArray, iv: ByteArray): ByteArray {
            if (failDecrypt) throw GeneralSecurityException("simulated keystore failure")
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            return cipher.doFinal(ciphertext)
        }
    }

    private class InMemoryWearEntryStore(initial: List<WearExchangeEntry>) : WearExchangeEntryStore {
        private val held = MutableStateFlow(initial)
        private val tokens = linkedMapOf<String, String>()
        override val entries: Flow<List<WearExchangeEntry>> = held
        override suspend fun all(): List<WearExchangeEntry> = held.value
        override suspend fun put(entry: WearExchangeEntry) {
            held.value = held.value.filterNot { it.identity == entry.identity } + entry
        }
        override suspend fun remove(identity: String) {
            held.value = held.value.filterNot { it.identity == identity }
        }
        override suspend fun setOutgoing(identity: String) {
            held.value = held.value.map { it.copy(outgoing = it.identity == identity) }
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

    private class InMemoryCoreEntryStore : EntryStore {
        private val list = mutableListOf<ExchangeAccountEntry>()
        override suspend fun getEntry(): CoreDeviceExchangeAccountEntry? =
            list.firstOrNull()?.toDeviceExchangeAccountEntry()
        override suspend fun saveEntry(entry: CoreDeviceExchangeAccountEntry): Boolean = true
        override suspend fun removeEntry() { list.removeFirstOrNull() }
        override suspend fun hasAccount(): Boolean = list.isNotEmpty()
        override suspend fun getAccountEntry(): ExchangeAccountEntry? = list.firstOrNull()
        override suspend fun getAccountEntries(): List<ExchangeAccountEntry> = list.toList()
        override suspend fun saveAccountEntry(entry: ExchangeAccountEntry): Boolean {
            list.removeAll { it.entryId == entry.entryId || it.identity == entry.identity }
            list += entry
            return true
        }
        override suspend fun addAccountEntry(entry: ExchangeAccountEntry): Boolean = saveAccountEntry(entry)
        override suspend fun updateState(entryId: String, state: ExchangeAccountState) = Unit
        override suspend fun updateState(state: ExchangeAccountState) = Unit
        override suspend fun getEntryById(entryId: String): ExchangeAccountEntry? =
            list.firstOrNull { it.entryId == entryId }
        override suspend fun removeEntry(entryId: String) { list.removeAll { it.entryId == entryId } }
    }

    private class InMemoryCoreSecretStore : SecretStore {
        private val map = linkedMapOf<String, String>()
        override suspend fun token(entry: CoreDeviceExchangeAccountEntry): String? = map[entry.identity]
        override suspend fun save(entry: CoreDeviceExchangeAccountEntry, token: String): Boolean {
            map[entry.identity] = token
            return true
        }
        override suspend fun forget(entry: CoreDeviceExchangeAccountEntry) { map.remove(entry.identity) }
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = linkedMapOf<String, Any?>()
        override fun getAll(): MutableMap<String, *> = data.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = key in data
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = linkedMapOf<String, Any?>()
            private val removed = mutableSetOf<String>()
            private var clearAll = false
            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = this
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) removed += key }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean {
                apply()
                return true
            }
            override fun apply() {
                if (clearAll) data.clear()
                removed.forEach(data::remove)
                data.putAll(pending)
            }
        }
        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit
    }

    private companion object {
        const val WATCH_ID = "WATCHDEVICEID000000001"
        const val REMOVER_ID = "REMOVERDEVICEID0000001"
        const val TARGET_A_ID = "TARGETADEVICEID0000001"
        const val TARGET_B_ID = "TARGETBDEVICEID0000001"
        const val NOW_MS = 1_750_000_000_000L
        const val AES_KEY_BYTES = 32
        const val GCM_IV_BYTES = 12
        const val GCM_TAG_BITS = 128
    }
}
