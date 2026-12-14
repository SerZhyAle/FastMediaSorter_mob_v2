package com.sza.fastmediasorter.ui.settings.ticket.helpers

import com.sza.fastmediasorter.R
import com.sza.fastmediasorter.domain.model.ticket.TicketDestination
import com.sza.fastmediasorter.domain.model.ticket.TicketProject
import com.sza.fastmediasorter.domain.repository.TicketDirectChannelStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** S5554: formatting rules for computer destination and project picker labels. */
class TicketDestinationPickerManagerTest {

    @Test
    fun `formatDirectLabel formats single receiver name with computer context and falls back when empty or multiple`() {
        val fallback = "My computer (Share Manager)"
        val named: (String) -> String = { name -> "My computer ($name, Share Manager)" }
        assertEquals(
            "My computer (SZAMEDIA, Share Manager)",
            TicketDestinationPickerManager.formatDirectLabel(listOf("SZAMEDIA"), fallback, named),
        )
        assertEquals(
            fallback,
            TicketDestinationPickerManager.formatDirectLabel(emptyList(), fallback, named),
        )
        assertEquals(
            fallback,
            TicketDestinationPickerManager.formatDirectLabel(listOf("PC-1", "PC-2"), fallback, named),
        )
        assertEquals(
            fallback,
            TicketDestinationPickerManager.formatDirectLabel(listOf("   "), fallback, named),
        )
    }

    @Test
    fun `directStatusMessageRes clears warning when receiver is ready or Drive is selected`() {
        assertEquals(
            R.string.ticket_inbox_direct_reason_no_receiver,
            TicketDestinationPickerManager.directStatusMessageRes(
                TicketDirectChannelStatus.NoReceiver,
                TicketDestination.ExchangeDirect,
            ),
        )
        assertEquals(
            R.string.ticket_inbox_direct_reason_unavailable,
            TicketDestinationPickerManager.directStatusMessageRes(
                TicketDirectChannelStatus.Unreachable,
                TicketDestination.ExchangeDirect,
            ),
        )
        assertNull(
            TicketDestinationPickerManager.directStatusMessageRes(
                TicketDirectChannelStatus.Ready(listOf("SZAMEDIA")),
                TicketDestination.ExchangeDirect,
            ),
        )
        assertNull(
            TicketDestinationPickerManager.directStatusMessageRes(
                TicketDirectChannelStatus.NoReceiver,
                TicketDestination.Drive,
            ),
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
