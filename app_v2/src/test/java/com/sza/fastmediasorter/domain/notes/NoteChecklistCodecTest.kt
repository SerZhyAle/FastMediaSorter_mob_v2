package com.sza.fastmediasorter.domain.notes

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NoteChecklistCodecTest {

    @Test
    fun `tri-state cycles plain to ready to done to plain`() {
        assertEquals(NoteChecklistItemState.READY, NoteChecklistItemState.PLAIN.next())
        assertEquals(NoteChecklistItemState.DONE, NoteChecklistItemState.READY.next())
        assertEquals(NoteChecklistItemState.PLAIN, NoteChecklistItemState.DONE.next())
    }

    @Test
    fun `parses canonical and sync prefixes`() {
        assertEquals(
            ParsedChecklistLine(NoteChecklistItemState.PLAIN, "milk"),
            NoteChecklistCodec.parseLine("- milk"),
        )
        assertEquals(
            ParsedChecklistLine(NoteChecklistItemState.PLAIN, "bread"),
            NoteChecklistCodec.parseLine("[ ] bread"),
        )
        assertEquals(
            ParsedChecklistLine(NoteChecklistItemState.READY, "apples"),
            NoteChecklistCodec.parseLine("+ apples"),
        )
        assertEquals(
            ParsedChecklistLine(NoteChecklistItemState.READY, "pears"),
            NoteChecklistCodec.parseLine("[~] pears"),
        )
        assertEquals(
            ParsedChecklistLine(NoteChecklistItemState.DONE, "butter"),
            NoteChecklistCodec.parseLine("[x] butter"),
        )
        assertEquals(
            ParsedChecklistLine(NoteChecklistItemState.DONE, "cheese"),
            NoteChecklistCodec.parseLine("[X] cheese"),
        )
        assertNull(NoteChecklistCodec.parseLine("plain text line"))
    }

    @Test
    fun `detects untitled and titled checklist documents`() {
        assertTrue(NoteChecklistCodec.isChecklistDocument("- milk\n+ bread\n[x] eggs"))
        assertTrue(NoteChecklistCodec.isChecklistDocument("Groceries\n\n- milk\r\n[x] eggs"))
        assertFalse(NoteChecklistCodec.isChecklistDocument("Groceries\n\n- milk\nnot an item"))
        assertFalse(NoteChecklistCodec.isChecklistDocument(""))
        assertFalse(NoteChecklistCodec.isChecklistDocument("just a plain note"))
    }

    @Test
    fun `toggle text to list and back preserves text and title`() {
        val plain = "Packing\n\npassport\ncharger"

        val listText = NoteChecklistCodec.toggleMode(plain, toListMode = true)
        assertEquals("Packing\n\n- passport\n- charger", listText)
        assertTrue(NoteChecklistCodec.isChecklistDocument(listText))

        val plainAgain = NoteChecklistCodec.toggleMode(listText, toListMode = false)
        assertEquals(plain, plainAgain)
    }

    @Test
    fun `blank note opens with one empty item and serializes empty when untouched`() {
        val doc = NoteChecklistCodec.fromText("")
        assertEquals(1, doc.items.size)
        assertEquals("", doc.items[0].text)
        assertEquals(NoteChecklistItemState.PLAIN, doc.items[0].state)
        assertEquals("", NoteChecklistCodec.serialize(doc))
    }

    @Test
    fun `leaving list mode without edits returns the markdown source verbatim`() {
        val source = "- milk\n\n- bread\n"

        assertEquals(source, NoteChecklistCodec.restoreText(source, NoteChecklistCodec.fromText(source)))
    }

    @Test
    fun `leaving list mode with edits keeps the prefixes of a checklist source`() {
        val source = "- milk\n- bread"
        val edited = NoteChecklistCodec.fromText("- milk\n[x] bread")

        assertEquals("- milk\n[x] bread", NoteChecklistCodec.restoreText(source, edited))
    }

    @Test
    fun `leaving list mode with edits keeps a plain source plain`() {
        val edited = NoteChecklistCodec.fromText("milk\neggs")

        assertEquals("milk\neggs", NoteChecklistCodec.restoreText("milk", edited))
    }
}
