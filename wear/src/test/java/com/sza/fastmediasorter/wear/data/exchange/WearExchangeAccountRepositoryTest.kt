package com.sza.fastmediasorter.wear.data.exchange

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch

/** S4158: the watch's entry lifecycle - items AA, AB and AD as the watch applies them, and the outgoing mark. */
class WearExchangeAccountRepositoryTest {

    private val store = MemoryStore()
    private val client = mockk<WearExchangeAccountClient>()
    private val profile = WearExchangeDeviceProfile("Galaxy Watch", "2.6.0")
    private val e2e = FakeWearExchangeE2eStore()
    private val streams = mockk<WearExchangeControlStreams>(relaxed = true)
    private val circleStore = mockk<WearExchangeCircleStore>(relaxed = true) {
        coEvery { existing(any()) } returns null
    }
    private val repository = WearExchangeAccountRepository(client, store, profile, e2e, streams, circleStore)

    @Test
    fun `the first entry is enrolled with a fresh id, stored with its token and made outgoing`() = runBlocking {
        val sent = slot<WearExchangeEntry>()
        every { client.enroll(capture(sent), CODE, profile, any()) } returns WearExchangeEnrollResult.Enrolled(TOKEN)

        val result = repository.enroll(join())

        assertTrue(result is WearExchangeEnrollResult.Enrolled)
        val held = store.all().single()
        assertEquals(sent.captured.deviceId, held.deviceId)
        assertEquals(PIN, held.pinnedCertificate)
        assertTrue(held.outgoing)
        assertEquals(TOKEN, store.token(held.identity))
        verify(exactly = 1) { streams.restart(held.identity) }
    }

    @Test
    fun `the key handed over beside the leaf is enrolled with and kept`() = runBlocking {
        val sent = slot<WearExchangeEntry>()
        every { client.enroll(capture(sent), CODE, profile, any()) } returns WearExchangeEnrollResult.Enrolled(TOKEN)

        repository.enroll(join().copy(pinnedKey = KEY))

        assertEquals(KEY, sent.captured.pinnedKey)
        assertEquals(KEY, store.all().single().pinnedKey)
    }

    @Test
    fun `the same identity re-enrolls with its id and keeps its mark`() = runBlocking {
        store.put(WearExchangeEntry("other.example.net", PORT, LOGIN, "BBBB", null, outgoing = true))
        val held = WearExchangeEntry(HOST, PORT, "OWNER", HELD_ID, null, outgoing = false)
        store.put(held)
        store.saveToken(held.identity, TOKEN)
        val sent = slot<WearExchangeEntry>()
        every { client.enroll(capture(sent), CODE, profile, any()) } returns WearExchangeEnrollResult.Enrolled(TOKEN)

        repository.enroll(join())

        assertEquals(HELD_ID, sent.captured.deviceId)
        assertEquals(2, store.all().size)
        val renewed = store.all().first { it.deviceId == HELD_ID }
        assertFalse(renewed.outgoing)
        assertEquals(PIN, renewed.pinnedCertificate)
        verify(exactly = 1) { streams.restart(renewed.identity) }
    }

    @Test
    fun `re-enrollment preserves stored deviceName from previous watch entry`() = runBlocking {
        val held = WearExchangeEntry(
            HOST,
            PORT,
            LOGIN,
            HELD_ID,
            null,
            outgoing = true,
            deviceName = "Legacy Watch Name",
        )
        store.put(held)
        store.saveToken(held.identity, TOKEN)
        val sentProfile = slot<WearExchangeDeviceProfile>()
        every {
            client.enroll(any(), CODE, capture(sentProfile), any())
        } returns WearExchangeEnrollResult.Enrolled(TOKEN)

        repository.enroll(join())

        assertEquals("Legacy Watch Name", sentProfile.captured.deviceName)
        assertEquals("Legacy Watch Name", store.all().single().deviceName)
    }

    @Test
    fun `a second entry joins the list without taking the mark`() = runBlocking {
        store.put(WearExchangeEntry("other.example.net", PORT, LOGIN, "BBBB", null, outgoing = true))
        every { client.enroll(any(), CODE, profile, any()) } returns WearExchangeEnrollResult.Enrolled(TOKEN)

        repository.enroll(join())

        assertEquals(1, store.all().count { it.outgoing })
        assertEquals("BBBB", store.all().single { it.outgoing }.deviceId)
    }

    @Test
    fun `an id collision regenerates the fresh id once`() = runBlocking {
        val ids = mutableListOf<String>()
        every { client.enroll(any(), CODE, profile, any()) } answers {
            ids += firstArg<WearExchangeEntry>().deviceId
            if (ids.size == 1) {
                WearExchangeEnrollResult.Refused(WearExchangeEnvelope.REASON_ID_COLLISION)
            } else {
                WearExchangeEnrollResult.Enrolled(TOKEN)
            }
        }

        repository.enroll(join())

        assertEquals(2, ids.size)
        assertNotEquals(ids[0], ids[1])
        assertEquals(ids[1], store.all().single().deviceId)
    }

    @Test
    fun `a refusal stores nothing`() = runBlocking {
        every { client.enroll(any(), CODE, profile, any()) } returns WearExchangeEnrollResult.Refused("bad-credentials")

        assertEquals(WearExchangeEnrollResult.Refused("bad-credentials"), repository.enroll(join()))
        assertTrue(store.all().isEmpty())
        verify(exactly = 0) { streams.restart(any()) }
    }

    @Test
    fun `a token the store refused leaves no entry`() = runBlocking {
        store.acceptTokens = false
        every { client.enroll(any(), CODE, profile, any()) } returns WearExchangeEnrollResult.Enrolled(TOKEN)

        val result = repository.enroll(join())

        assertEquals(WearExchangeEnrollResult.Refused(WearExchangeEnrollResult.REASON_TOKEN_NOT_STORED), result)
        assertTrue(store.all().isEmpty())
    }

    @Test
    fun `removing the outgoing entry revokes it and moves the mark`() = runBlocking {
        val outgoing = WearExchangeEntry(HOST, PORT, LOGIN, HELD_ID, null, outgoing = true)
        store.put(outgoing)
        store.put(WearExchangeEntry("other.example.net", PORT, LOGIN, "BBBB", null))
        store.saveToken(outgoing.identity, TOKEN)
        every { client.revokeOwnDevice(outgoing, TOKEN, "2.6.0") } returns Unit

        assertEquals(WearExchangeRemoval.REVOKED, repository.remove(outgoing))
        assertNull(store.token(outgoing.identity))
        assertEquals("BBBB", store.all().single { it.outgoing }.deviceId)
    }

    @Test
    fun `removing the outgoing entry skips a guest and marks the first member left`() = runBlocking {
        val outgoing = WearExchangeEntry(HOST, PORT, LOGIN, HELD_ID, null, outgoing = true)
        store.put(outgoing)
        store.put(
            WearExchangeEntry(
                "guest.example.net",
                PORT,
                LOGIN,
                "CCCC",
                null,
                accountKind = WearExchangeEntry.ACCOUNT_KIND_GUEST,
            ),
        )
        store.put(WearExchangeEntry("other.example.net", PORT, LOGIN, "BBBB", null))
        every { client.revokeOwnDevice(any(), any(), any()) } throws IOException("down")

        repository.remove(outgoing)

        assertEquals(listOf("BBBB"), store.all().filter { it.outgoing }.map { it.deviceId })
    }

    @Test
    fun `an unreachable server still forgets the entry`() = runBlocking {
        val entry = WearExchangeEntry(HOST, PORT, LOGIN, HELD_ID, null, outgoing = true)
        store.put(entry)
        store.saveToken(entry.identity, TOKEN)
        every { client.revokeOwnDevice(any(), any(), any()) } throws IOException("down")

        assertEquals(WearExchangeRemoval.FORGOTTEN_LOCALLY, repository.remove(entry))
        assertTrue(store.all().isEmpty())
        verify(exactly = 1) { client.revokeOwnDevice(any(), any(), any()) }
    }

    @Test
    fun `a removal cancelled after the revoke still forgets the token the key and the entry`() = runBlocking {
        val entry = WearExchangeEntry(HOST, PORT, LOGIN, HELD_ID, null, outgoing = true)
        store.put(entry)
        store.saveToken(entry.identity, TOKEN)
        e2e.keyFor(HELD_ID)
        store.yieldOnWrite = true
        lateinit var caller: Job
        every { client.revokeOwnDevice(any(), any(), any()) } answers { caller.cancel() }

        caller = launch { repository.remove(entry) }
        caller.join()

        assertNull(store.token(entry.identity))
        assertNull(e2e.existing(HELD_ID))
        assertTrue(store.all().isEmpty())
    }

    @Test
    fun `a hand-over arriving during a removal waits until the removal is done`() = runBlocking {
        val entry = WearExchangeEntry(HOST, PORT, LOGIN, HELD_ID, null, outgoing = true)
        store.put(entry)
        store.saveToken(entry.identity, TOKEN)
        val revokeStarted = CountDownLatch(1)
        val releaseRevoke = CountDownLatch(1)
        val order = CopyOnWriteArrayList<String>()
        every { client.revokeOwnDevice(any(), any(), any()) } answers {
            revokeStarted.countDown()
            releaseRevoke.await()
            order += "revoked"
            Unit
        }
        every { client.enroll(any(), CODE, profile, any()) } answers {
            order += "enrolling"
            WearExchangeEnrollResult.Enrolled(TOKEN)
        }

        val removal = async { repository.remove(entry) }
        withContext(Dispatchers.IO) { revokeStarted.await() }
        val handOver = async { repository.enroll(join()) }
        delay(SETTLE_MS)
        releaseRevoke.countDown()
        removal.await()
        handOver.await()

        assertEquals(listOf("revoked", "enrolling"), order)
        assertEquals(1, store.all().size)
    }

    @Test
    fun `setting the outgoing entry clears the others`() = runBlocking {
        val first = WearExchangeEntry(HOST, PORT, LOGIN, HELD_ID, null, outgoing = true)
        val second = WearExchangeEntry("other.example.net", PORT, LOGIN, "BBBB", null)
        store.put(first)
        store.put(second)

        repository.setOutgoing(second)

        assertEquals(listOf("BBBB"), store.all().filter { it.outgoing }.map { it.deviceId })
    }

    private fun join() = WearExchangeJoin(HOST, PORT, LOGIN, PIN, CODE)

    private class MemoryStore : WearExchangeEntryStore {
        private val held = MutableStateFlow<List<WearExchangeEntry>>(emptyList())
        private val tokens = mutableMapOf<String, String>()
        var acceptTokens = true

        /** Makes a delete a cancellation point, as the encrypted store's disk writes are. */
        var yieldOnWrite = false

        override val entries: Flow<List<WearExchangeEntry>> = held

        override suspend fun all(): List<WearExchangeEntry> = held.value

        // Every write goes through item DS, as in the encrypted store.
        override suspend fun put(entry: WearExchangeEntry) {
            val index = held.value.indexOfFirst { it.identity == entry.identity }
            write(if (index < 0) held.value + entry else held.value.toMutableList().apply { set(index, entry) })
        }

        override suspend fun remove(identity: String) {
            if (yieldOnWrite) yield()
            write(held.value.filterNot { it.identity == identity })
        }

        override suspend fun setOutgoing(identity: String) {
            write(held.value.map { it.copy(outgoing = it.identity == identity) })
        }

        private fun write(next: List<WearExchangeEntry>) {
            held.value = WearExchangeOutgoingRule.normalize(next)
        }

        override suspend fun token(identity: String): String? = tokens[identity]

        override suspend fun saveToken(identity: String, token: String): Boolean {
            if (acceptTokens) tokens[identity] = token
            return acceptTokens
        }

        override suspend fun forgetToken(identity: String) {
            if (yieldOnWrite) yield()
            tokens.remove(identity)
        }
    }

    private companion object {
        const val SETTLE_MS = 200L
        const val HOST = "exchange.example.net"
        const val PORT = 44_022
        const val LOGIN = "owner"
        const val HELD_ID = "AAAAAAAAAAAAAAAAAAAAAA"
        const val TOKEN = "tok3n"
        const val CODE = "7KQ2M9XA"
        const val PIN = "SHA256:pinned"
        const val KEY = "SHA256:key"
    }
}
