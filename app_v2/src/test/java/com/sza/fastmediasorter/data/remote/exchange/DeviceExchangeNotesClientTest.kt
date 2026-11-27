package com.sza.fastmediasorter.data.remote.exchange

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.sza.fastmediasorter.data.remote.sftp.anywhere.ExchangeConnection
import com.sza.fastmediasorter.domain.model.DeviceExchangeWelcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.Socket

class DeviceExchangeNotesClientTest {

    @Test
    fun `full listing continues below the starting cursor until the final page`() {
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

        assertThrows(DeviceExchangeWireException::class.java) { wire.session.list(HORIZON - 1) }
    }

    @Test
    fun `disconnect before the terminal page is rejected`() {
        val wire = NotesWire(page(NOTE_A, FIRST, more = true))

        assertThrows(DeviceExchangeWireException::class.java) { wire.session.list(HORIZON - 1) }
    }

    @Test
    fun `conflict without current is distinct from a malformed current`() {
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
    fun `a capacity refusal is classified as too large`() {
        val wire = NotesWire(refused(DeviceExchangeEnvelope.REASON_CAPACITY))

        assertEquals(ExchangeNotesPutResult.TooLarge, wire.session.put(NOTE_A, FIRST, null))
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

    private class NotesWire(vararg responses: DeviceExchangeEnvelope) {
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
            recipients = emptyList(),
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
