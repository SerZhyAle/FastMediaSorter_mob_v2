package com.sza.fastmediasorter.wear.data.exchange

import com.google.gson.JsonObject
import com.sza.fastmediasorter.data.security.e2e.E2eDeviceKey
import com.sza.fastmediasorter.data.security.e2e.E2eRecipient
import com.sza.fastmediasorter.data.security.e2e.E2eSealedBox
import com.sza.fastmediasorter.data.security.e2e.E2eSelf
import com.sza.fastmediasorter.wear.data.network.FakeWearExchangeEntryStore
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue

/** S4228: the `sftp-share` records of a `directory` answer, as the watch reads them for its account list. */
class WearExchangeDirectoryClientTest {

    private val phone = E2eSelf(PHONE_ID, E2eDeviceKey.generate())
    private val watch = E2eSelf(WATCH_ID, E2eDeviceKey.generate())
    private val sealing = WearSealing(watch, emptyList(), mapOf(PHONE_ID to phone.key.kem))

    private fun sealed(resourceId: String, root: String?, sender: E2eSelf = phone): String {
        val access = JsonObject().apply {
            addProperty("descriptor", CODE)
            root?.let { addProperty("root", it) }
        }
        val recipients = listOf(E2eRecipient(WATCH_ID, watch.key.publicKey))
        return E2eSealedBox.seal(access, E2eSealedBox.accessContext(resourceId), sender, recipients).toString()
    }

    private fun folders(directory: WearExchangeEnvelope) =
        WearExchangeDirectoryClient.foldersOf(directory) { record, id ->
            WearExchangeDirectoryClient.openSealedAccess(sealing, record, id)
        }

    @Test
    fun `an open and a protected sealed share are read and an unreadable one is dropped alone`() {
        val directory = WearExchangeEnvelope.decode(
            """{"schemaVersion":2,"type":"directory","revision":3,"resources":[""" +
                """{"resourceId":"r-open","kind":"sftp-share","name":"Photos",""" +
                """"sealedAccess":${sealed("r-open", "/photos/")}},""" +
                """{"resourceId":"r-pin","kind":"sftp-share","name":"Vault","protection":{"scheme":"pin-v1"},""" +
                """"sealedAccess":${sealed("r-pin", "vault")}},""" +
                """{"resourceId":"r-future","kind":"sftp-share","name":"Future","protection":{"scheme":"pin-v9"},""" +
                """"sealedAccess":${sealed("r-future", null)}},""" +
                """{"resourceId":"r-other","kind":"smb-share","name":"Other",""" +
                """"sealedAccess":${sealed("r-other", null)}}""" +
                """]}"""
        )

        val folders = folders(directory)

        assertEquals(listOf("r-open", "r-pin"), folders.map { it.resourceId })
        assertEquals("photos", folders[0].root)
        assertFalse(folders[0].pinProtected)
        assertTrue(folders[1].pinProtected)
        assertEquals("SHA256:abc", folders[1].code.hostKeyFingerprint)
    }

    @Test
    fun `a clear access through the server, a moved box and an untrusted sender are never used`() {
        val stranger = E2eSelf(PHONE_ID, E2eDeviceKey.generate())
        val directory = WearExchangeEnvelope.decode(
            """{"schemaVersion":2,"type":"directory","revision":3,"resources":[""" +
                """{"resourceId":"r-clear","kind":"sftp-share","name":"Clear","access":{"descriptor":"$CODE"}},""" +
                """{"resourceId":"r-moved","kind":"sftp-share","name":"Moved",""" +
                """"sealedAccess":${sealed("r-elsewhere", null)}},""" +
                """{"resourceId":"r-forged","kind":"sftp-share","name":"Forged",""" +
                """"sealedAccess":${sealed("r-forged", null, stranger)}}""" +
                """]}"""
        )

        assertTrue(folders(directory).isEmpty())
    }

    @Test
    fun `a record whose fingerprint differs from the opened descriptor is dropped`() {
        val directory = WearExchangeEnvelope.decode(
            """{"schemaVersion":2,"type":"directory","revision":3,"resources":[""" +
                """{"resourceId":"r-open","kind":"sftp-share","name":"Photos","hostKeyFingerprint":"SHA256:other",""" +
                """"sealedAccess":${sealed("r-open", null)}}""" +
                """]}"""
        )

        assertTrue(folders(directory).isEmpty())
    }

    @Test
    fun `a directory without resources lists nothing`() {
        val directory = WearExchangeEnvelope.decode("""{"schemaVersion":2,"type":"directory","revision":1}""")

        assertTrue(folders(directory).isEmpty())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `calling folders from main dispatcher writes list on io dispatcher`() = runBlocking {
        val mainExecutor = Executors.newSingleThreadExecutor { Thread(it, MAIN_THREAD_NAME) }
        // The control loop's blocking read holds one IO thread for the whole stream, as on Dispatchers.IO; a single
        // thread would leave send() queued behind it forever.
        val ioExecutor = Executors.newFixedThreadPool(IO_THREADS) { Thread(it, IO_THREAD_NAME) }
        val mainDispatcher = mainExecutor.asCoroutineDispatcher()
        val ioDispatcher = ioExecutor.asCoroutineDispatcher()
        Dispatchers.setMain(mainDispatcher)
        try {
            val entry = WearExchangeEntry("exchange.example", PORT, "owner", WATCH_ID, null)
            val incoming = LinkedBlockingQueue<WearExchangeEnvelope>()
            val sendThreads = mutableMapOf<String, String>()
            val session = mockk<WearExchangeSession>(relaxed = true)
            every { session.welcome } returns WearExchangeWelcome(
                publicEndpoint = null,
                keepaliveSeconds = WearExchangeKeepalive.KEEPALIVE_SECONDS,
                features = emptyList(),
            )
            every { session.send(any()) } answers {
                val envelope = firstArg<WearExchangeEnvelope>()
                // Coroutine debug mode, on under -ea, appends " @coroutine#N" to the running thread's name.
                sendThreads[envelope.type] = Thread.currentThread().name.substringBefore(" @coroutine")
                if (envelope.type == WearExchangeEnvelope.TYPE_LIST) {
                    incoming.put(WearExchangeEnvelope.decode("""{"schemaVersion":2,"type":"directory","revision":1}"""))
                }
            }
            // A closed socket ends the blocked read; without that the loop reads on and run() never returns.
            val closed = WearExchangeEnvelope.of(WearExchangeEnvelope.TYPE_BYE)
            every { session.receive() } answers { incoming.take().takeUnless { it === closed } }
            every { session.close() } answers { incoming.put(closed) }

            val opener = mockk<WearExchangeSessionOpener>()
            coEvery { opener.open(entry, any(), any(), any()) } returns session

            val streams = WearExchangeControlStreams(FakeWearExchangeEntryStore(entry), opener, ioDispatcher)
            val e2e = mockk<WearExchangeE2e>()
            coEvery { e2e.sealing(entry, any()) } returns sealing
            val client = WearExchangeDirectoryClient(streams, e2e)

            val runJob = launch(ioDispatcher) { streams.run(MutableStateFlow(true)) }
            try {
                val folders = withContext(Dispatchers.Main) { client.folders(entry) }
                assertTrue(folders.isEmpty())
                assertEquals(IO_THREAD_NAME, sendThreads[WearExchangeEnvelope.TYPE_LIST])
                assertNotEquals(MAIN_THREAD_NAME, sendThreads[WearExchangeEnvelope.TYPE_LIST])
            } finally {
                runJob.cancel()
            }
        } finally {
            Dispatchers.resetMain()
            mainDispatcher.close()
            ioDispatcher.close()
        }
    }

    private companion object {
        const val CODE = "FMSSFTP1:h=192.168.1.20&p=2222&u=fms&pw=secret&fp=SHA256%3Aabc"
        const val PHONE_ID = "phone-1"
        const val WATCH_ID = "watch-1"
        const val PORT = 8443
        const val MAIN_THREAD_NAME = "wear-test-main"
        const val IO_THREAD_NAME = "wear-test-io"
        const val IO_THREADS = 4
    }
}
