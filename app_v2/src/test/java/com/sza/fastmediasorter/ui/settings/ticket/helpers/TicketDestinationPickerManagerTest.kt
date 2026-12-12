package com.sza.fastmediasorter.ui.settings.ticket.helpers

import com.sza.fastmediasorter.domain.model.ticket.TicketProject
import org.junit.Assert.assertEquals
import org.junit.Test

/** S5554: formatting rules for computer destination and project picker labels. */
class TicketDestinationPickerManagerTest {

    @Test
    fun `formatDirectLabel returns single receiver name and falls back when empty or multiple`() {
        assertEquals(
            "SZAMEDIA",
            TicketDestinationPickerManager.formatDirectLabel(listOf("SZAMEDIA"), "My computer"),
        )
        assertEquals(
            "My computer",
            TicketDestinationPickerManager.formatDirectLabel(emptyList(), "My computer"),
        )
        assertEquals(
            "My computer",
            TicketDestinationPickerManager.formatDirectLabel(listOf("PC-1", "PC-2"), "My computer"),
        )
        assertEquals(
            "My computer",
            TicketDestinationPickerManager.formatDirectLabel(listOf("   "), "My computer"),
        )
    }

    @Test
    fun `formatProjectLabels omits keys for unique names and keeps keys for duplicates or blank names`() {
        val projects = listOf(
            TicketProject(key = "lab-kettle", name = "Kettle"),
            TicketProject(key = "fms-a", name = "FastMediaSorter"),
            TicketProject(key = "fms-win", name = "fastmediasorter"),
            TicketProject(key = "unnamed", name = "   "),
        )

        val labels = TicketDestinationPickerManager.formatProjectLabels(projects)

        assertEquals(
            listOf("Kettle", "FastMediaSorter (fms-a)", "fastmediasorter (fms-win)", "unnamed"),
            labels,
        )
    }
}
