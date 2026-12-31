package com.sza.fastmediasorter.data.remote.exchange

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.sza.fastmediasorter.data.remote.sftp.anywhere.ExchangeConnection
import com.sza.fastmediasorter.data.security.e2e.E2eDeviceKey
import com.sza.fastmediasorter.data.security.e2e.E2eRecipient
import com.sza.fastmediasorter.data.security.e2e.E2eSealedBox
import com.sza.fastmediasorter.data.security.e2e.E2eSelf
import com.sza.fastmediasorter.domain.model.DeviceExchangeAccountEntry
import com.sza.fastmediasorter.domain.model.DeviceExchangeWelcome
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.Socket

class DeviceExchangeNotesClientTest {

    @Test
    fun `full listing continues below the starting cursor until the final page`() = runBlocking {
        val wire = NotesWire(page(NOTE_A, FIRST, more = true), page(NOTE_B, LAST, more = false))
        val result = wire.session.list(HORIZON - 1) as ExchangeNotesListResult.Listed

        assertEquals(listOf(NOTE_A, NOTE_B), result.listing.notes.map { it.record.noteId })
        assertEquals(COUNTER, result.listing.notesRevision)
        val (firstRequest, secondRequest) = wire.requests()
        assertEquals(HORIZON - 1, firstRequest.members.get(ExchangeNotesEnvelopes.KEY_SINCE).asLong)
        assertNull(firstRequest.boolean(ExchangeNotesEnvelopes.KEY_FULL))
        assertEquals(FIRST, secondRequest.members.get(ExchangeNotesEnvelopes.KEY_SINCE).asLong)
        assertEquals(true, secondRequest.boolean(ExchangeNotesEnvelopes.KEY_FULL))
    }

    @Test
    fun `stalled continuation is rejected before exposing a snapshot`() {
        val repeated = page(NOTE_A, FIRST, more = true)
        val wire = NotesWire(repeated, repeated)

        assertThrows(DeviceExchangeWireException::class.java) {
            runBlocking { wire.session.list(HORIZON - 1) }
        }
    }

    @Test
    fun `disconnect before the terminal page is rejected`() {
        val wire = NotesWire(page(NOTE_A, FIRST, more = true))

        assertThrows(DeviceExchangeWireException::class.java) {
            runBlocking { wire.session.list(HORIZON - 1) }
        }
    }

    @Test
    fun `conflict without current is distinct from a malformed current`() = runBlocking {
        val reason = ExchangeNotesEnvelopes.REASON_NOTE_CONFLICT
        val absent = NotesWire(refused(reason))
        val malformed = NotesWire(
            refused(reason).apply {
                members.add(ExchangeNotesEnvelopes.KEY_CURRENT, JsonObject())
            }
        )

        assertEquals(ExchangeNotesPutResult.Conflict(null), absent.session.put(NOTE_A, FIRST, null))
        assertEquals(ExchangeNotesPutResult.Refused(reason), malformed.session.put(NOTE_A, FIRST, null))
    }

    @Test
    fun `a capacity refusal is classified as too large`() = runBlocking {
        val wire = NotesWire(refused(DeviceExchangeEnvelope.REASON_CAPACITY))

        assertEquals(ExchangeNotesPutResult.TooLarge, wire.session.put(NOTE_A, FIRST, null))
    }

    @Test
    fun `list exposes session recipients and each sealed record recipient ids`() = runBlocking {
        val selfKey = E2eDeviceKey.generate()
        val peerKey = E2eDeviceKey.generate()
        val self = E2eSelf("self-dev", selfKey)
        val selfRecipient = E2eRecipient("self-dev", selfKey.pair.publicKey)
        val peerRecipient = E2eRecipient("peer-dev", peerKey.pair.publicKey)
        val sealedBox = E2eSealedBox.seal(
            payload = JsonObject().apply {
                addProperty("formatVersion", 1)
                addProperty("kind", "text")
                addProperty("text", "hi")
                addProperty("createdAt", "2026-11-14T10:00:00Z")
                addProperty("updatedAt", "2026-11-14T10:00:00Z")
            },
            context = E2eSealedBox.noteContext(NOTE_A),
            sender = self,
            recipients = listOf(selfRecipient),
        )
        val response = DeviceExchangeEnvelope.of(ExchangeNotesEnvelopes.TYPE_NOTES_CHANGES) {
            addProperty(ExchangeNotesEnvelopes.KEY_NOTES_REVISION, COUNTER)
            addProperty(ExchangeNotesEnvelopes.KEY_NOTES_HORIZON, 0L)
            addProperty(ExchangeNotesEnvelopes.KEY_MORE, false)
            addProperty(ExchangeNotesEnvelopes.KEY_FULL, false)
            add(
                ExchangeNotesEnvelopes.KEY_RECORDS,
                JsonArray().apply {
                    add(
                        JsonObject().apply {
                            addProperty(ExchangeNotesEnvelopes.KEY_NOTE_ID, NOTE_A)
                            addProperty(ExchangeNotesEnvelopes.KEY_REVISION, FIRST)
                            addProperty(ExchangeNotesEnvelopes.KEY_DELETED, false)
                            add(ExchangeNotesEnvelopes.KEY_SEALED, sealedBox)
                        }
                    )
                },
            )
        }
        val wire = NotesWire(
            response,
            recipients = listOf(selfRecipient, peerRecipient),
        )

        val result = wire.session.list(0L) as ExchangeNotesListResult.Listed

        assertEquals(setOf("self-dev", "peer-dev"), result.listing.recipientIds)
        assertEquals(setOf("self-dev"), result.listing.notes.single().recipientIds)
    }

    @Test
    fun `withNotesSession reuses live control stream and defers when connecting`() = runBlocking {
        val entry = DeviceExchangeAccountEntry(
            host = "exchange.example",
            port = 8443,
            login = "alice",
            deviceId = "AAAAAAAAAAAAAAAAAAAAAA",
            pinnedCertificate = null,
        )
        val accounts = mockk<DeviceExchangeAccountClient>(relaxed = true)
        val welcome = DeviceExchangeWelcome(
            account = "alice",
            publicEndpoint = null,
            keepaliveSeconds = null,
            features = listOf(DeviceExchangeAccountEntry.FEATURE_NOTES, DeviceExchangeAccountEntry.FEATURE_SEALED),
            serverVersion = null,
            accountKind = DeviceExchangeAccountEntry.ACCOUNT_KIND_MEMBER,
        )
        val liveStream = object : LiveControlStream {
            override val welcome: DeviceExchangeWelcome = welcome
            override suspend fun request(
                envelope: DeviceExchangeEnvelope,
                expectedTypes: Set<String>,
                timeoutMs: Long,
            ): DeviceExchangeEnvelope = when (envelope.type) {
                DeviceExchangeEnvelope.TYPE_LIST -> DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_DIRECTORY) {
                    addProperty("revision", 1L)
                    add("devices", JsonArray())
                }
                ExchangeNotesEnvelopes.TYPE_NOTES_LIST -> page(NOTE_A, FIRST, more = false)
                else -> error("unexpected envelope: ${envelope.type}")
            }
        }
        val reusingClient = DeviceExchangeNotesClient(
            accounts = accounts,
            liveControl = ExchangeLiveControlAccess { LiveControlLookup.Live(liveStream) },
        )
        val listed = reusingClient.list(entry, 0L, ExchangeClipboardKeySource { null })
        assertEquals(ExchangeNotesOutcome.Done::class.java, listed.result.javaClass)
        coVerify(exactly = 0) { accounts.openAuthenticated(any(), any()) }

        val connectingClient = DeviceExchangeNotesClient(
            accounts = accounts,
            liveControl = ExchangeLiveControlAccess { LiveControlLookup.Connecting },
        )
        assertThrows(IOException::class.java) {
            runBlocking { connectingClient.list(entry, 0L, ExchangeClipboardKeySource { null }) }
        }
        coVerify(exactly = 0) { accounts.openAuthenticated(any(), any()) }
    }

    private fun refused(reason: String) = DeviceExchangeEnvelope.of(DeviceExchangeEnvelope.TYPE_REFUSED) {
        addProperty(DeviceExchangeEnvelope.KEY_REASON, reason)
    }

    private fun page(noteId: String, revision: Long, more: Boolean) =
        DeviceExchangeEnvelope.of(ExchangeNotesEnvelopes.TYPE_NOTES_CHANGES) {
            addProperty(ExchangeNotesEnvelopes.KEY_NOTES_REVISION, COUNTER)
            addProperty(ExchangeNotesEnvelopes.KEY_NOTES_HORIZON, HORIZON)
            addProperty(ExchangeNotesEnvelopes.KEY_MORE, more)
            addProperty(ExchangeNotesEnvelopes.KEY_FULL, true)
            add(
                ExchangeNotesEnvelopes.KEY_RECORDS,
                JsonArray().apply {
                    add(
                        JsonObject().apply {
                            addProperty(ExchangeNotesEnvelopes.KEY_NOTE_ID, noteId)
                            addProperty(ExchangeNotesEnvelopes.KEY_REVISION, revision)
                            addProperty(ExchangeNotesEnvelopes.KEY_DELETED, true)
                        }
                    )
                }
            )
        }

    private class NotesWire(
        vararg responses: DeviceExchangeEnvelope,
        recipients: List<E2eRecipient> = emptyList(),
    ) {
        private val output = ByteArrayOutputStream()
        private val input = ByteArrayInputStream(
            ByteArrayOutputStream().apply {
                responses.forEach { DeviceExchangeFrameCodec.write(this, it, FRAME_LIMIT) }
            }.toByteArray()
        )
        private val socket = object : Socket() {
            override fun getInputStream() = input
            override fun getOutputStream() = output
        }
        private val welcome = DeviceExchangeWelcome(null, null, null, emptyList(), null)
        val session = ExchangeNotesSession(
            DeviceExchangeSession(ExchangeConnection(socket, "fake"), welcome),
            keys = null,
            recipients = recipients,
        )

        fun requests(): List<DeviceExchangeEnvelope> {
            val written = ByteArrayInputStream(output.toByteArray())
            return generateSequence { DeviceExchangeFrameCodec.read(written, FRAME_LIMIT) }.toList()
        }
    }

    private companion object {
        const val FIRST = 3L
        const val LAST = 5L
        const val HORIZON = 9L
        const val COUNTER = 10L
        const val NOTE_A = "0f8fad5b-d9cb-469f-a165-70867728950e"
        const val NOTE_B = "7c9e6679-7425-40de-944b-e07fc1f90ae7"
        const val FRAME_LIMIT = DeviceExchangeFrameCodec.MAX_FRAME_BODY_AUTHENTICATED
    }
}
