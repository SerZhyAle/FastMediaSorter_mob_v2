package com.sza.fastmediasorter.data.migration

import android.content.SharedPreferences
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import com.sza.fastmediasorter.data.local.db.ResourceDao
import com.sza.fastmediasorter.data.local.db.ResourceEntity
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeAccountClient
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeDirectory
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeEnvelope
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeRefusedException
import com.sza.fastmediasorter.data.remote.exchange.DeviceExchangeTokenStore
import com.sza.fastmediasorter.data.remote.exchange.ExchangeResourcePinStore
import com.sza.fastmediasorter.data.remote.exchange.InMemoryE2eKeyStore
import com.sza.fastmediasorter.data.repository.DeviceExchangeAccountRepository
import com.sza.fastmediasorter.data.repository.settings.DeviceExchangeAccountStore
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.ResourceType
import com.sza.fastmediasorter.domain.model.SftpRendezvousResource
import com.sza.fastmediasorter.domain.remotecontrol.DeviceQuestionRepository
import com.sza.fastmediasorter.domain.remotecontrol.RemoteControlRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class ExchangeRevokedAccountCleanupTest {

    private val store = DeviceExchangeAccountStore(InMemoryPreferencesStore())
    private val tokens = MemoryTokens()
    private val client = mockk<DeviceExchangeAccountClient>()
    private val pins = mockk<ExchangeResourcePinStore>(relaxed = true)
    private val resourceDao = mockk<ResourceDao>(relaxed = true)
    private val sentinel = FakeSharedPreferences()

    private fun TestScope.createCleanup(): ExchangeRevokedAccountCleanup {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val repo = DeviceExchangeAccountRepository(
            client = client,
            store = store,
            tokens = tokens,
            pins = pins,
            resourceDao = resourceDao,
            e2eKeys = InMemoryE2eKeyStore(),
            remoteControl = mockk<RemoteControlRepository>(relaxed = true),
            deviceQuestions = mockk<DeviceQuestionRepository>(relaxed = true),
            ioDispatcher = dispatcher,
        )
        return ExchangeRevokedAccountCleanup(
            sentinelPrefs = sentinel,
            accountStore = store,
            tokenStore = tokens,
            accountRepository = repo,
            resourceDao = resourceDao,
            ioDispatcher = dispatcher,
            probeTimeoutMs = TEST_TIMEOUT_MS,
        )
    }

    @Test
    fun `dead account beside live account on same server is removed and matching folders rebind`() = runTest {
        val dead = entry("lab-main", "dev-dead")
        val live = entry("sza", "dev-live")
        store.put(dead)
        store.put(live)
        tokens.save(live, "live-token")
        val folder = ResourceEntity(
            id = 5L,
            name = "Photos",
            path = "sftp://192.168.1.5:2222/Photos",
            type = ResourceType.SFTP,
            hostKeyFingerprint = FINGERPRINT,
            exchangeAccount = dead.identity,
            exchangeResourceId = "r1",
            isAvailable = true,
        )
        coEvery { resourceDao.getByExchangeAccount(dead.identity) } returns listOf(folder)
        coEvery { resourceDao.getAllResourcesSync() } returns listOf(folder)
        coEvery { client.listDirectory(live) } returns DeviceExchangeDirectory(
            revision = 1L,
            devices = emptyList(),
            resources = listOf(
                SftpRendezvousResource(
                    resourceId = "r2",
                    deviceId = "pc",
                    kind = SftpRendezvousResource.KIND_SFTP_SHARE,
                    name = "Photos",
                    descriptor = null,
                    updatedAtMs = 1L,
                    writtenAtMs = 1L,
                    ttlSeconds = 60L,
                    hostKeyFingerprint = FINGERPRINT,
                    identityRoot = "Photos",
                ),
            ),
            broadcasts = emptyList(),
        )

        val done = createCleanup().runIfNeeded()

        assertTrue(done)
        assertTrue(sentinel.getBoolean(ExchangeRevokedAccountCleanup.KEY_DONE, false))
        assertEquals(listOf(live.identity), store.snapshot().map { it.identity })
        coVerify { resourceDao.rebindExchangeResource(5L, live.identity, "r2") }
    }

    @Test
    fun `only revoked account stays marked revoked for user actions and resources turn unavailable`() = runTest {
        val dead = entry("lab-main", "dev-dead")
        store.put(dead)
        tokens.save(dead, "old-token")
        // The store hands the only producing entry the outgoing flag, so the stubs match by identity.
        coEvery { client.listDirectory(match { it.identity == dead.identity }) } throws
            DeviceExchangeRefusedException(DeviceExchangeEnvelope.REASON_DEVICE_REVOKED)
        coEvery { resourceDao.getAllResourcesSync() } returns emptyList()

        val done = createCleanup().runIfNeeded()

        assertTrue(done)
        val kept = store.snapshot().single()
        assertTrue(kept.revoked)
        assertFalse(kept.outgoing)
        coVerify { resourceDao.markExchangeAccountUnavailable(dead.identity) }
    }

    @Test
    fun `unreachable server is never removed or marked revoked and leaves sentinel unset`() = runTest {
        val live = entry("sza", "dev-live")
        store.put(live)
        tokens.save(live, "live-token")
        coEvery { client.listDirectory(match { it.identity == live.identity }) } throws IOException("offline")
        coEvery { resourceDao.getAllResourcesSync() } returns emptyList()

        val done = createCleanup().runIfNeeded()

        assertFalse(done)
        assertFalse(sentinel.getBoolean(ExchangeRevokedAccountCleanup.KEY_DONE, false))
        val kept = store.snapshot().single()
        assertFalse(kept.revoked)
    }

    @Test
    fun `two live accounts on same server stay untouched`() = runTest {
        val first = entry("alice", "dev-1")
        val second = entry("bob", "dev-2")
        store.put(first)
        store.put(second)
        tokens.save(first, "tok-1")
        tokens.save(second, "tok-2")
        val emptyDir = DeviceExchangeDirectory(1L, emptyList(), emptyList(), emptyList())
        coEvery { client.listDirectory(match { it.identity == first.identity }) } returns emptyDir
        coEvery { client.listDirectory(match { it.identity == second.identity }) } returns emptyDir
        coEvery { resourceDao.getAllResourcesSync() } returns emptyList()

        val done = createCleanup().runIfNeeded()

        assertTrue(done)
        assertEquals(setOf(first.identity, second.identity), store.snapshot().map { it.identity }.toSet())
        assertTrue(store.snapshot().all { it.isLive })
    }

    private fun entry(login: String, deviceId: String) = DeviceExchangeAccountEntry(
        host = "193.178.50.43",
        port = 22022,
        login = login,
        deviceId = deviceId,
        pinnedCertificate = null,
    )

    private class InMemoryPreferencesStore : DataStore<Preferences> {
        private val state = MutableStateFlow(emptyPreferences())
        override val data: Flow<Preferences> = state

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            transform(state.value).also { state.value = it }
    }

    private class MemoryTokens : DeviceExchangeTokenStore {
        private val values = mutableMapOf<String, String>()
        override suspend fun token(entry: DeviceExchangeAccountEntry): String? = values[entry.identity]
        override suspend fun save(entry: DeviceExchangeAccountEntry, token: String): Boolean {
            values[entry.identity] = token
            return true
        }
        override suspend fun forget(entry: DeviceExchangeAccountEntry) {
            values.remove(entry.identity)
        }
    }

    private class FakeSharedPreferences : SharedPreferences {
        private val values = mutableMapOf<String, Any?>()
        override fun getAll(): MutableMap<String, *> = values.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = values[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = values[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = values[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = values[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = values[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = values.containsKey(key)
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val staged = mutableMapOf<String, Any?>()
            override fun putString(key: String?, value: String?) = apply { key?.let { staged[it] = value } }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = this
            override fun putInt(key: String?, value: Int) = apply { key?.let { staged[it] = value } }
            override fun putLong(key: String?, value: Long) = apply { key?.let { staged[it] = value } }
            override fun putFloat(key: String?, value: Float) = apply { key?.let { staged[it] = value } }
            override fun putBoolean(key: String?, value: Boolean) = apply { key?.let { staged[it] = value } }
            override fun remove(key: String?) = apply { key?.let { staged[it] = null } }
            override fun clear() = apply { values.clear() }
            override fun commit(): Boolean {
                apply()
                return true
            }
            override fun apply() {
                staged.forEach { (k, v) -> if (v == null) values.remove(k) else values[k] = v }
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
        const val TEST_TIMEOUT_MS = 1_000L
        const val FINGERPRINT = "SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU"
    }
}
