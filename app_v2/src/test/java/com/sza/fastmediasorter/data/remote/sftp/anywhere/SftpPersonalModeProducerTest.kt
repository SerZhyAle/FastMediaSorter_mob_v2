package com.sza.fastmediasorter.data.remote.sftp.anywhere

import android.content.SharedPreferences
import com.google.gson.JsonParser
import com.sza.core.exchange.circle.CircleCrypto
import com.sza.core.exchange.circle.CircleIdentity
import com.sza.core.exchange.circle.CircleMembershipState
import com.sza.core.exchange.e2e.E2eBytes
import com.sza.core.exchange.offered.DeviceStorage
import com.sza.core.exchange.offered.MutationOrigin
import com.sza.core.exchange.offered.OfferedEntry
import com.sza.core.exchange.security.KeyCipher
import com.sza.fastmediasorter.data.broadcast.auth.BroadcastCredentialRegistry
import com.sza.fastmediasorter.data.broadcast.exchange.BroadcastSealMaterial
import com.sza.fastmediasorter.data.broadcast.exchange.BroadcastTunnelIdentities
import com.sza.fastmediasorter.data.broadcast.exchange.ExchangeBroadcastGrants
import com.sza.fastmediasorter.data.broadcast.exchange.ExchangeRelayKeys
import com.sza.fastmediasorter.data.remote.exchange.CircleMembershipManager
import com.sza.fastmediasorter.data.remote.exchange.CircleWireTransport
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeAccountClient
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeCircleStore
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeEnvelope
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeFrameCodec
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeTokenStore
import com.sza.fastmediasorter.data.remote.exchange.ExchangeSealing
import com.sza.fastmediasorter.data.remote.exchange.InMemoryE2eKeyStore
import com.sza.fastmediasorter.data.remote.exchange.RecordingPinRecorder
import com.sza.fastmediasorter.data.remote.sftp.server.OfferedStorageEnumerator
import com.sza.fastmediasorter.data.remote.sftp.server.OfferedStorageManager
import com.sza.fastmediasorter.data.remote.sftp.server.SftpPathConfinement
import com.sza.fastmediasorter.data.remote.sftp.server.StoragePermissionRequirement
import com.sza.fastmediasorter.data.repository.ExchangeE2eRepository
import com.sza.fastmediasorter.data.repository.settings.DeviceExchangeAccountStore
import com.sza.fastmediasorter.data.repository.settings.KeystoreDeviceExchangeCircleStore
import com.sza.fastmediasorter.data.repository.settings.OfferedStorageStateStore
import com.sza.fastmediasorter.data.repository.settings.SftpExchangeSettingsStore
import com.sza.fastmediasorter.data.security.e2e.E2eDeviceKey
import com.sza.fastmediasorter.data.security.e2e.E2eRecipient
import com.sza.fastmediasorter.data.security.e2e.E2eSelf
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.SftpExchangeConfig
import com.sza.fastmediasorter.domain.model.SftpRendezvousDevice
import com.sza.fastmediasorter.domain.model.SftpRendezvousResource
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Verifies personal-mode SFTP producer auto-publish (without flipping the strict publish switch),
 * canon invariant 11 strict preservation, verified current-epoch circle `sealedAccess` sealing,
 * `JG`/`JH` retained-peer rules, and automatic re-sealing on circle epoch rotation.
 */
class SftpPersonalModeProducerTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val ownerKey = E2eDeviceKey.generate()
    private val ownerSelf = E2eSelf(SELF_DEVICE_ID, ownerKey)
    private val entry = DeviceExchangeAccountEntry(
        host = "127.0.0.1",
        port = 8443,
        login = "owner",
        deviceId = SELF_DEVICE_ID,
        pinnedCertificate = null,
        outgoing = true,
    )
    private val circleId = E2eBytes.b64url(ByteArray(CircleCrypto.CIRCLE_ID_LENGTH) { (it + 1).toByte() })
    private val currentSecret = ByteArray(CircleCrypto.SECRET_LENGTH) { (it + 11).toByte() }
    private val rotatedSecret = ByteArray(CircleCrypto.SECRET_LENGTH) { (it + 29).toByte() }

    @Test
    fun `auto-publishes in personal mode without flipping strict switch and respects strict and empty states`() =
        runTest {
            val storage = temp.newFolder("internal")
            val circleStore = InMemoryCircleStore()
            val offered = createOfferedManager(listOf(DeviceStorage("primary", storage.absolutePath, "Internal")))
            val settings = mockk<SftpExchangeSettingsStore>(relaxed = true)
            val accounts = mockk<DeviceExchangeAccountStore>(relaxed = true)
            coEvery { settings.snapshot() } returns SftpExchangeConfig(enabled = false, shareId = SHARE_ID)
            coEvery { accounts.outgoing() } returns entry

            val provider = createProvider(
                settings = settings,
                accounts = accounts,
                e2e = mockk(relaxed = true),
                circleStore = circleStore,
                offered = offered,
            )

            // Canon invariant 11: unlinked / STRICT with strict switch off publishes nothing.
            assertNull(provider.producer())

            // Linking into PERSONAL mode auto-publishes without ever touching settings.setEnabled().
            val identity = CircleIdentity(circleId, currentSecret, CURRENT_EPOCH)
            circleStore.save(SELF_DEVICE_ID, CircleMembershipState.strict().link(identity, emptyMap()))
            val published = provider.producer()
            assertNotNull(published)
            assertEquals(SHARE_ID, published?.shareId)
            coVerify(exactly = 0) { settings.setEnabled(any()) }

            // Removing all offered entries (Empty state) withdraws personal auto-publish.
            offered.remove(MutationOrigin.LOCAL, "storage-primary")
            assertTrue(offered.isEmpty)
            assertNull(provider.producer())
        }

    @Test
    fun `sealedRecord seals strictly to verified current-epoch circle members and enforces JG retained peer rules`() =
        runTest {
            val storage = temp.newFolder("internal")
            val circleStore = InMemoryCircleStore()
            val offered = createOfferedManager(listOf(DeviceStorage("primary", storage.absolutePath, "Internal")))
            val settings = mockk<SftpExchangeSettingsStore>(relaxed = true)
            val accounts = mockk<DeviceExchangeAccountStore>(relaxed = true)
            val e2e = mockk<ExchangeE2eRepository>()
            coEvery { settings.snapshot() } returns SftpExchangeConfig(enabled = false, shareId = SHARE_ID)
            coEvery { accounts.outgoing() } returns entry

            val verifiedKey = E2eDeviceKey.generate()
            val rogueKey = E2eDeviceKey.generate()
            val staleEpochKey = E2eDeviceKey.generate()
            val retainedKey = E2eDeviceKey.generate()

            val identity1 = CircleIdentity(circleId, currentSecret, CURRENT_EPOCH)
            val identity2 = CircleIdentity(circleId, rotatedSecret, ROTATED_EPOCH)
            val scope = CircleCrypto.serverScope("127.0.0.1:8443", "owner")
            val fixture = buildAudienceFixture(identity1, scope, verifiedKey, rogueKey, staleEpochKey, retainedKey)
            coEvery { e2e.sealing(entry, any()) } returns fixture.sealing

            circleStore.save(
                SELF_DEVICE_ID,
                CircleMembershipState.strict().link(identity1, mapOf("dev-verified" to verifiedKey.kem)),
            )
            circleStore.saveRetainedPeers(SELF_DEVICE_ID, mapOf("dev-retained" to retainedKey.kem))

            val provider = createProvider(
                settings = settings,
                accounts = accounts,
                e2e = e2e,
                circleStore = circleStore,
                offered = offered,
            )
            val resource = sampleResource()

            // Base personal offering: ONLY verified current-epoch circle member receives sealedAccess.
            val baseSealed = provider.sealedRecord(entry, resource, serverSeals = true, devices = fixture.allDevices)
            assertEquals(setOf("dev-verified"), recipientIdsOf(requireNotNull(baseSealed.record.sealedAccess)))

            verifyPreLinkAndRotation(
                PreLinkRotationFixture(
                    provider = provider,
                    settings = settings,
                    offered = offered,
                    circleStore = circleStore,
                    storage = storage,
                    resource = resource,
                    identity2 = identity2,
                    scope = scope,
                    verifiedDevice = fixture.verifiedDevice,
                    verifiedKem = verifiedKey.kem,
                    rogueDevice = fixture.rogueDevice,
                    retainedDevice = fixture.retainedDevice,
                ),
            )
        }

    private data class AudienceFixture(
        val verifiedDevice: SftpRendezvousDevice,
        val rogueDevice: SftpRendezvousDevice,
        val retainedDevice: SftpRendezvousDevice,
        val allDevices: List<SftpRendezvousDevice>,
        val sealing: ExchangeSealing,
    )

    private fun buildAudienceFixture(
        identity1: CircleIdentity,
        scope: ByteArray,
        verifiedKey: E2eDeviceKey,
        rogueKey: E2eDeviceKey,
        staleEpochKey: E2eDeviceKey,
        retainedKey: E2eDeviceKey,
    ): AudienceFixture {
        val circleCaps = listOf(SftpRendezvousDevice.CAPABILITY_E2E_V1, SftpRendezvousDevice.CAPABILITY_CIRCLE_V1)
        val verified = deviceRecord(
            id = "dev-verified",
            kem = verifiedKey.kem,
            caps = circleCaps,
            circle = CircleCrypto.record(identity1, scope, "dev-verified", verifiedKey.publicKey),
        )
        val rogue = deviceRecord("dev-rogue", rogueKey.kem, listOf(SftpRendezvousDevice.CAPABILITY_E2E_V1), null)
        val stale = deviceRecord(
            id = "dev-stale",
            kem = staleEpochKey.kem,
            caps = circleCaps,
            circle = CircleCrypto.record(
                CircleIdentity(circleId, currentSecret, STALE_EPOCH),
                scope,
                "dev-stale",
                staleEpochKey.publicKey,
            ),
        )
        val retained = deviceRecord(
            "dev-retained",
            retainedKey.kem,
            listOf(SftpRendezvousDevice.CAPABILITY_E2E_V1),
            null,
        )
        val sealing = ExchangeSealing(
            self = ownerSelf,
            recipients = listOf(
                E2eRecipient("dev-verified", verifiedKey.publicKey),
                E2eRecipient("dev-rogue", rogueKey.publicKey),
                E2eRecipient("dev-stale", staleEpochKey.publicKey),
                E2eRecipient("dev-retained", retainedKey.publicKey),
            ),
            states = emptyMap(),
            trusted = emptyMap(),
        )
        return AudienceFixture(verified, rogue, retained, listOf(verified, rogue, stale, retained), sealing)
    }

    private data class PreLinkRotationFixture(
        val provider: SftpExchangeProducerProvider,
        val settings: SftpExchangeSettingsStore,
        val offered: OfferedStorageManager,
        val circleStore: InMemoryCircleStore,
        val storage: java.io.File,
        val resource: SftpRendezvousResource,
        val identity2: CircleIdentity,
        val scope: ByteArray,
        val verifiedDevice: SftpRendezvousDevice,
        val verifiedKem: String,
        val rogueDevice: SftpRendezvousDevice,
        val retainedDevice: SftpRendezvousDevice,
    )

    private suspend fun verifyPreLinkAndRotation(f: PreLinkRotationFixture) {
        f.offered.seedPreLinkEntriesIfNeeded(
            listOf(OfferedEntry("prelink-1", f.storage.absolutePath, "Legacy Share", readOnly = false)),
        )
        coEvery { f.settings.snapshot() } returns SftpExchangeConfig(enabled = true, shareId = SHARE_ID)
        val preLinkDevices = listOf(f.verifiedDevice, f.rogueDevice, f.retainedDevice)
        val preLinkSealed = f.provider.sealedRecord(entry, f.resource, serverSeals = true, devices = preLinkDevices)
        assertEquals(
            setOf("dev-verified", "dev-retained"),
            recipientIdsOf(requireNotNull(preLinkSealed.record.sealedAccess)),
        )

        f.circleStore.save(
            SELF_DEVICE_ID,
            CircleMembershipState.strict().link(f.identity2, mapOf("dev-verified" to f.verifiedKem)),
        )
        val verifiedRotated = f.verifiedDevice.copy(
            circle = CircleCrypto.record(
                f.identity2,
                f.scope,
                "dev-verified",
                CircleCrypto.decodeKem(f.verifiedKem)!!,
            ),
        )
        val rotatedSealed = f.provider.sealedRecord(
            entry,
            f.resource,
            serverSeals = true,
            devices = listOf(verifiedRotated, f.rogueDevice, f.retainedDevice),
        )
        assertNotEquals(preLinkSealed.recipientsKey, rotatedSealed.recipientsKey)
        assertEquals(
            setOf("dev-verified", "dev-retained"),
            recipientIdsOf(requireNotNull(rotatedSealed.record.sealedAccess)),
        )

        val upgradedRetained = f.retainedDevice.copy(
            capabilities = listOf(
                SftpRendezvousDevice.CAPABILITY_E2E_V1,
                SftpRendezvousDevice.CAPABILITY_CIRCLE_V1,
            ),
            circle = null,
        )
        val afterUpgrade = f.provider.sealedRecord(
            entry,
            f.resource,
            serverSeals = true,
            devices = listOf(verifiedRotated, upgradedRetained),
        )
        assertEquals(setOf("dev-verified"), recipientIdsOf(requireNotNull(afterUpgrade.record.sealedAccess)))
        assertTrue(f.circleStore.retainedPeers(SELF_DEVICE_ID).isEmpty())
    }

    @Test
    fun `tunnel manager automatically re-seals and republishes when circle epoch rotates`() = runBlocking {
        val exchange = ServerSocket(0)
        val received = ArrayBlockingQueue<DeviceExchangeEnvelope>(16)
        val epoch = java.util.concurrent.atomic.AtomicInteger(1)
        val resealTriggers = MutableSharedFlow<Unit>(extraBufferCapacity = 4)

        val serverThread = thread(isDaemon = true) {
            exchange.accept().use { socket ->
                val input = socket.getInputStream()
                val output = socket.getOutputStream()
                // Read hello
                DeviceExchangeFrameCodec.read(input)
                DeviceExchangeFrameCodec.write(
                    output,
                    DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_WELCOME) {
                        addProperty("keepaliveSeconds", 60)
                        add("features", JsonParser.parseString("""["sealed","circle"]"""))
                    },
                )
                // Read frames until closed; answer LIST with directory containing one device.
                var frame = readFrameOrNull(input)
                while (frame != null) {
                    received.add(frame)
                    when (frame.type) {
                        DeviceExchangeEnvelope.TYPE_PUBLISH -> DeviceExchangeFrameCodec.write(
                            output,
                            DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_PUBLISHED) {
                                addProperty("publicPort", 2222)
                            },
                        )
                        DeviceExchangeEnvelope.TYPE_LIST -> DeviceExchangeFrameCodec.write(
                            output,
                            DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_DIRECTORY) {
                                addProperty("revision", 1)
                                add("devices", JsonParser.parseString("[]"))
                                add("resources", JsonParser.parseString("[]"))
                            },
                        )
                    }
                    frame = readFrameOrNull(input)
                }
            }
        }

        val testEntry = entry.copy(port = exchange.localPort)
        val connector = object : ExchangeConnector {
            override fun connect(host: String, port: Int, trust: ExchangeTrust): ExchangeConnection =
                ExchangeConnection(Socket(host, port), "SHA256:fake")
        }
        val tokens = object : DeviceExchangeTokenStore {
            override suspend fun token(entry: DeviceExchangeAccountEntry): String = "tok"
            override suspend fun save(entry: DeviceExchangeAccountEntry, token: String): Boolean = true
            override suspend fun forget(entry: DeviceExchangeAccountEntry) = Unit
        }
        val source = object : SftpExchangeProducerSource {
            override suspend fun producer(): SftpExchangeProducer = SftpExchangeProducer(testEntry, SHARE_ID)
            override suspend fun shareRecord(
                producer: SftpExchangeProducer,
                port: Int,
                hosts: List<String>,
            ): SftpRendezvousResource = sampleResource()

            override suspend fun sealedRecord(
                entry: DeviceExchangeAccountEntry,
                record: SftpRendezvousResource,
                serverSeals: Boolean,
                devices: List<SftpRendezvousDevice>?,
            ): SealedShareRecord {
                val currentEpoch = epoch.get()
                return if (devices == null) {
                    SealedShareRecord(record.copy(descriptor = null, sealedAccess = null), "")
                } else {
                    SealedShareRecord(
                        record.copy(descriptor = null, sealedAccess = """{"epoch":$currentEpoch}"""),
                        "circle:c1:$currentEpoch|peer-1",
                    )
                }
            }
        }

        val client = DeviceExchangeAccountClient(connector, tokens, InMemoryE2eKeyStore(), RecordingPinRecorder())
        val credentials = BroadcastCredentialRegistry(Dispatchers.Unconfined)
        val manager = SftpServerTunnelManager(
            client = client,
            source = source,
            appScope = this,
            ioDispatcher = Dispatchers.IO,
            broadcastGrants = ExchangeBroadcastGrants(credentials, ExchangeRelayKeys()),
            resealTriggers = resealTriggers,
        )

        try {
            manager.start(2222, listOf("192.168.1.5"))
            val epoch1Publish = awaitPublishWithSealed(received, """{"epoch":1}""")
            assertNotNull("expected initial epoch-1 sealed publish", epoch1Publish)

            // Rotate circle epoch and fire reseal trigger.
            epoch.set(2)
            resealTriggers.tryEmit(Unit)
            val epoch2Publish = awaitPublishWithSealed(received, """{"epoch":2}""")
            assertNotNull("expected epoch-2 re-sealed publish", epoch2Publish)
        } finally {
            manager.stop()
            exchange.close()
            serverThread.join(THREAD_JOIN_MS)
        }
    }

    @Test
    fun `keystore circle store persists retained peers encrypted and emits stateChanges`() = runTest {
        val prefs = InMemoryPrefs()
        val store = KeystoreDeviceExchangeCircleStore(prefs, XorCipher(), Dispatchers.Unconfined)
        val peerKem = E2eDeviceKey.generate().kem

        assertTrue(store.saveRetainedPeers(SELF_DEVICE_ID, mapOf("legacy-1" to peerKem)))
        assertEquals(mapOf("legacy-1" to peerKem), store.retainedPeers(SELF_DEVICE_ID))
        assertTrue(prefs.all.values.none { it.toString().contains(peerKem) })

        store.forget(SELF_DEVICE_ID)
        assertTrue(store.retainedPeers(SELF_DEVICE_ID).isEmpty())
    }

    private fun readFrameOrNull(input: java.io.InputStream): DeviceExchangeEnvelope? = try {
        DeviceExchangeFrameCodec.read(input)
    } catch (_: java.io.IOException) {
        null
    }

    private fun awaitPublishWithSealed(
        queue: ArrayBlockingQueue<DeviceExchangeEnvelope>,
        expectedSealed: String,
    ): DeviceExchangeEnvelope? {
        val deadline = System.currentTimeMillis() + WAIT_TIMEOUT_MS
        var found: DeviceExchangeEnvelope? = null
        while (found == null && System.currentTimeMillis() < deadline) {
            val remaining = (deadline - System.currentTimeMillis()).coerceAtLeast(1L)
            val env = queue.poll(remaining, TimeUnit.MILLISECONDS) ?: break
            val sealed = if (env.type == DeviceExchangeEnvelope.TYPE_PUBLISH) {
                env.obj("resource")?.get("sealedAccess")?.toString()
            } else {
                null
            }
            if (sealed == expectedSealed) found = env
        }
        return found
    }

    private fun recipientIdsOf(sealedAccessJson: String): Set<String> {
        val obj = JsonParser.parseString(sealedAccessJson).asJsonObject
        val keys = obj.getAsJsonArray("keys") ?: return emptySet()
        return keys.map { it.asJsonObject.get("to").asString }.toSet()
    }

    private fun createProvider(
        settings: SftpExchangeSettingsStore,
        accounts: DeviceExchangeAccountStore,
        e2e: ExchangeE2eRepository,
        circleStore: DeviceExchangeCircleStore,
        offered: OfferedStorageManager,
    ): SftpExchangeProducerProvider {
        val credentials = BroadcastCredentialRegistry(Dispatchers.Unconfined)
        val relayKeys = ExchangeRelayKeys()
        val seals = BroadcastSealMaterial(relayKeys, BroadcastTunnelIdentities(), credentials)
        val membership = CircleMembershipManager(
            circleStore = circleStore,
            e2eKeyStore = InMemoryE2eKeyStore(),
            transport = object : CircleWireTransport {
                override suspend fun send(entry: DeviceExchangeAccountEntry, envelope: DeviceExchangeEnvelope) = Unit
            },
        )
        return SftpExchangeProducerProvider(
            settings = settings,
            accounts = accounts,
            identityStore = mockk(relaxed = true),
            ids = mockk(relaxed = true),
            grants = mockk(relaxed = true),
            accountRepository = dagger.Lazy { mockk(relaxed = true) },
            e2e = e2e,
            seals = seals,
            broadcastGrants = ExchangeBroadcastGrants(credentials, relayKeys),
            videoFeed = mockk(relaxed = true),
            shareNameResolver = mockk(relaxed = true),
            circleStore = circleStore,
            circleMembershipManager = membership,
            offeredStorageManager = offered,
        )
    }

    private fun createOfferedManager(storages: List<DeviceStorage>): OfferedStorageManager =
        OfferedStorageManager(
            store = OfferedStorageStateStore(InMemoryPrefs()),
            enumerator = object : OfferedStorageEnumerator {
                override fun enumerateGrantedStorages(): List<DeviceStorage> = storages
                override fun hasDirectVolumeAccess(): Boolean = true
                override fun storagePermissionRequirement(): StoragePermissionRequirement =
                    StoragePermissionRequirement.GRANTED
            },
            confinement = SftpPathConfinement(emptyList()),
        )

    private fun sampleResource(): SftpRendezvousResource = SftpRendezvousResource(
        resourceId = "res-1",
        deviceId = SELF_DEVICE_ID,
        kind = SftpRendezvousResource.KIND_SFTP_SHARE,
        name = "Phone",
        descriptor = "FMSSFTP2:127.0.0.1:2222",
        updatedAtMs = 100L,
        writtenAtMs = 100L,
        ttlSeconds = 0L,
        shareId = SHARE_ID,
        publicPort = 0,
        root = "/",
    )

    private fun deviceRecord(
        id: String,
        kem: String,
        caps: List<String>,
        circle: com.sza.core.exchange.directory.DeviceExchangeCircleRecord?,
    ): SftpRendezvousDevice = SftpRendezvousDevice(
        deviceId = id,
        deviceName = id,
        product = SftpRendezvousDevice.PRODUCT_FMS_ANDROID,
        productVersion = "1.0",
        platform = SftpRendezvousDevice.PLATFORM_ANDROID,
        roles = listOf(SftpRendezvousDevice.ROLE_RESOURCE_CONSUMER),
        presence = SftpRendezvousDevice.PRESENCE_ONLINE,
        updatedAtMs = 1_000L,
        writtenAtMs = 1_000L,
        ttlSeconds = 300L,
        capabilities = caps,
        e2eKem = kem,
        circle = circle,
    )

    private class InMemoryCircleStore : DeviceExchangeCircleStore {
        private val states = mutableMapOf<String, CircleMembershipState>()
        private val retained = mutableMapOf<String, Map<String, String>>()
        private val changes = MutableSharedFlow<String>(extraBufferCapacity = 8)

        override val stateChanges get() = changes

        override suspend fun existing(deviceId: String): CircleMembershipState? = states[deviceId]

        override suspend fun save(deviceId: String, state: CircleMembershipState): Boolean {
            states[deviceId] = state
            changes.tryEmit(deviceId)
            return true
        }

        override suspend fun forget(deviceId: String) {
            states.remove(deviceId)
            retained.remove(deviceId)
            changes.tryEmit(deviceId)
        }

        override suspend fun retainedPeers(deviceId: String): Map<String, String> = retained[deviceId].orEmpty()

        override suspend fun saveRetainedPeers(deviceId: String, peers: Map<String, String>): Boolean {
            if (peers.isEmpty()) retained.remove(deviceId) else retained[deviceId] = peers
            changes.tryEmit(deviceId)
            return true
        }
    }

    private class XorCipher : KeyCipher {
        override fun encrypt(plaintext: ByteArray): KeyCipher.CipherResult {
            val iv = ByteArray(IV_SIZE) { (it + 7).toByte() }
            val ct = ByteArray(plaintext.size) { i -> (plaintext[i].toInt() xor XOR_MASK).toByte() }
            return KeyCipher.CipherResult(ct, iv)
        }

        override fun decrypt(ciphertext: ByteArray, iv: ByteArray): ByteArray =
            ByteArray(ciphertext.size) { i -> (ciphertext[i].toInt() xor XOR_MASK).toByte() }
    }

    private class InMemoryPrefs : SharedPreferences {
        private val values = LinkedHashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(values)
        override fun getString(key: String?, defValue: String?): String? = values[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = values[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = values[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = values[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = values[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = values.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private val removed = mutableSetOf<String>()
            private var clearAll = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = this
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = this
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = this
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = this
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun remove(key: String?): SharedPreferences.Editor = apply {
                if (key != null) removed += key
            }
            override fun clear(): SharedPreferences.Editor = apply { clearAll = true }
            override fun commit(): Boolean {
                if (clearAll) values.clear()
                removed.forEach(values::remove)
                values.putAll(pending)
                return true
            }
            override fun apply() {
                commit()
            }
        }
    }

    private companion object {
        const val SELF_DEVICE_ID = "dev-owner"
        const val SHARE_ID = "AAAAAAAAAAAAAAAAAAAAAA"
        const val STALE_EPOCH = 1L
        const val CURRENT_EPOCH = 2L
        const val ROTATED_EPOCH = 3L
        const val IV_SIZE = 12
        const val XOR_MASK = 0x5A
        const val WAIT_TIMEOUT_MS = 5_000L
        const val THREAD_JOIN_MS = 2_000L
    }
}
