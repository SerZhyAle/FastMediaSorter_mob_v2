package com.sza.fastmediasorter.domain.streams.marks

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the vectors leave to the product: the byte bounds, the cut into parts and texts without an address. */
class StreamMarksPartsTest {

    @Test
    fun `a state that fits is one part with the order in it`() {
        val state = stateOf(channels = 3)

        assertEquals(listOf(state), StreamMarksUpkeep.parts(state, WRITER))
    }

    @Test
    fun `parts are complete documents within the bound and merge back to the whole`() {
        val state = stateOf(channels = 200)
        val parts = requireNotNull(StreamMarksUpkeep.parts(state, WRITER, maxBytes = SMALL_PART))
        val documents = parts.map(WRITER::write)

        assertTrue(parts.size > 1)
        assertTrue(documents.all { it.size <= SMALL_PART })
        assertEquals(listOf(true), parts.map { it.order != null }.distinct().take(1))
        assertTrue(parts.drop(1).all { it.order == null })
        val read = documents.map { (StreamMarksReader.read(it) as StreamMarksRead.Accepted).state }
        assertEquals(state, StreamMarksMerge.merge(read.reversed()))
    }

    @Test
    fun `more than sixteen parts are refused`() {
        assertNull(StreamMarksUpkeep.parts(stateOf(channels = 400), WRITER, maxBytes = SMALL_PART / 2))
    }

    @Test
    fun `a document over the byte bound drops removals and keeps every mark that is on`() {
        val state = stateOf(channels = 100)
        val full = WRITER.write(state).size
        val fitted = requireNotNull(StreamMarksUpkeep.fit(state, WRITER, maxBytes = full - 1))

        assertTrue(WRITER.write(fitted).size < full)
        assertEquals(state.channels.filterValues { it.hasMarkOn }, fitted.channels.filterValues { it.hasMarkOn })
        assertEquals(state.channels.size - 1, fitted.channels.size)
    }

    @Test
    fun `marks that are on and do not fit write nothing`() {
        assertNull(StreamMarksUpkeep.fit(stateOf(channels = 100), WRITER, maxBytes = 1_000))
        assertNotNull(StreamMarksUpkeep.fit(StreamMarksState.EMPTY, WRITER))
    }

    @Test
    fun `an address the published bank lists is public, and a login elsewhere is not`() {
        val address = "https://radio.example.org/live.mp3?key=abc"
        val listed = StreamMarkAddress.identityOf(address)

        assertEquals(StreamMarkAddress.Verdict.PRIVATE, StreamMarkAddress.verdictOf(address))
        assertEquals(StreamMarkAddress.Verdict.OK, StreamMarkAddress.verdictOf(address) { it == listed })
    }

    @Test
    fun `a login cut by a slash in the password keeps the address private`() {
        val address = "http://name:pa/ss@host.example/x"

        assertEquals(StreamMarkAddress.Verdict.PRIVATE, StreamMarkAddress.verdictOf(address))
        assertEquals(StreamMarkAddress.Verdict.OK, StreamMarkAddress.verdictOf("http://[2001:db8::1]/x"))
    }

    @Test
    fun `a written title is cut to the bound`() {
        val details = ChannelDetails(address(1), "a".repeat(StreamMarksWire.MAX_TITLE_LENGTH + 1), "audio")
        val pin = MarkRegister(on = true, at = 1L, by = INSTALL_ID)
        val written = StreamMarksStateJson.write(MarkedChannel(details, pin, favorite = null))

        assertEquals(StreamMarksWire.MAX_TITLE_LENGTH, written.get(StreamMarksWire.KEY_TITLE).asString.length)
    }

    @Test
    fun `a change of a register at the bound stays within it`() {
        val details = ChannelDetails(address(1), "Channel 1", "audio")
        val identity = StreamMarkAddress.identityOf(details.url)
        val pin = MarkRegister(on = false, at = StreamMarksWire.MAX_AT, by = INSTALL_ID)
        val state = StreamMarksState(mapOf(identity to MarkedChannel(details, pin, favorite = null)), order = null)
        val observation = StreamMarksObservation(
            state = state,
            shown = ShownMarks(emptyList(), emptyList()),
            screen = StreamMarksScreen(listOf(details), emptyList()),
            notShowable = emptySet(),
            joining = null,
            now = 1L,
            installId = INSTALL_ID,
        )

        val changed = StreamMarksChanges.apply(observation).channels.getValue(identity).pin

        assertEquals(StreamMarksWire.MAX_AT, changed?.at)
        assertEquals(true, changed?.on)
    }

    @Test
    fun `no value prints an address or a title`() {
        val state = stateOf(channels = 2)
        val shown = ShownMarks(listOf(address(1)), emptyList())
        val screen = StreamMarksScreen(state.channels.values.map { it.details }, emptyList())
        val printed = "$state ${state.channels.values} $shown $screen"

        assertFalse(printed.contains("example.org"))
        assertFalse(printed.contains("Channel 1"))
    }

    private fun address(number: Int) = "https://radio.example.org/$number.mp3"

    // Every second channel is a removal; the pins are ordered backwards.
    private fun stateOf(channels: Int): StreamMarksState {
        val marked = (1..channels).associate { number ->
            val details = ChannelDetails(address(number), "Channel $number", "audio")
            val pin = MarkRegister(on = number % 2 == 1, at = number.toLong(), by = INSTALL_ID)
            StreamMarkAddress.identityOf(details.url) to MarkedChannel(details, pin, favorite = null)
        }
        val ids = marked.filterValues { it.hasMarkOn }.keys.map(StreamMarkAddress::idOf).reversed()
        return StreamMarksState(marked, PinOrder(at = channels + 1L, by = INSTALL_ID, ids = ids))
    }

    private companion object {
        const val INSTALL_ID = "11111111-1111-4111-8111-111111111111"
        const val SMALL_PART = 8_192
        val WRITER = StreamMarksWriter(INSTALL_ID, "vectors", writtenAt = "2026-12-24T12:00:00Z")
    }
}
