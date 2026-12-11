package com.sza.fastmediasorter.domain.notes

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NoteKeepExportFormatterTest {

    @Test
    fun `plain text mode keeps original body and strips txt extension from subject`() {
        val payload = NoteKeepExportFormatter.format(
            text = "Call Alex tomorrow",
            displayName = "Reminders.txt",
            explicitChecklistMode = false,
        )

        assertFalse(payload.exportedAsChecklist)
        assertEquals("Reminders", payload.subject)
        assertEquals("Call Alex tomorrow", payload.body)
    }

    @Test
    fun `list mode extracts note title into subject and writes one line per item`() {
        val payload = NoteKeepExportFormatter.format(
            text = "Shop\n\n- milk\n+ bread\n[x] eggs",
            displayName = "Shop.txt",
            explicitChecklistMode = null,
        )

        assertTrue(payload.exportedAsChecklist)
        assertEquals("Shop", payload.subject)
        assertEquals("- milk\n+ bread\n[x] eggs", payload.body)
    }

    @Test
    fun `explicit list mode formats plain lines as list items`() {
        val payload = NoteKeepExportFormatter.format(
            text = "tickets\npassport",
            displayName = "Trip.txt",
            explicitChecklistMode = true,
        )

        assertTrue(payload.exportedAsChecklist)
        assertEquals("Trip", payload.subject)
        assertEquals("- tickets\n- passport", payload.body)
    }
}
